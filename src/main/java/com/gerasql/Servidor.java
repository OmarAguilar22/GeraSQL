package com.gerasql;

import jdk.net.ExtendedSocketOptions;

import javax.net.ssl.SSLSocketFactory;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

// Único proceso con acceso al archivo. Escucha en un socket de Unix para los programas del mismo equipo,
// y opcionalmente en una dirección de red con TLS
public class Servidor implements AutoCloseable {

    private static final int MAX_CONEXIONES = 50;

    // Conexiones que aún no iniciaron sesión. De un mismo origen, como mucho MAX_CONEXIONES
    private static final int MAX_ENTRANDO = 200;

    private static final int MAX_INTENTOS = 3;

    // Tras varias contraseñas malas seguidas, el usuario espera
    private static final int MAX_FALLOS = 5;
    private static final Duration CASTIGO = Duration.ofMinutes(1);

    private record Fallos(int cantidad, long ultimo) {
    }

    private final Executor executor;
    private final Path ruta;
    private final Duration espera;
    private final ServerSocketChannel servidor;

    // null si no se atiende por red
    private ServerSocket red;

    private record Cupo(Semaphore entrando, Semaphore sesiones) {
        Cupo() {
            this(new Semaphore(MAX_ENTRANDO), new Semaphore(MAX_CONEXIONES));
        }
    }

    // Aparte: quien llene el de la red no impide entrar desde el propio equipo
    private final Cupo cupoLocal = new Cupo();
    private final Cupo cupoRed = new Cupo();

    private final Map<String, Integer> entrando = new ConcurrentHashMap<>();
    private final Map<String, Fallos> fallos = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reloj = Executors.newSingleThreadScheduledExecutor(tarea -> {
        Thread hilo = new Thread(tarea, "reloj");
        hilo.setDaemon(true);
        return hilo;
    });

    // espera: cuánto puede callar un cliente sin iniciar sesión o con una transacción abierta.
    // limite: duración máxima de una instrucción
    public Servidor(Executor executor, Path ruta, Duration espera, Duration limite) throws IOException {

        this.executor = executor;
        this.ruta = ruta;
        this.espera = espera;

        executor.setLimite(limite);

        // La base está bloqueada por este proceso: un socket anterior quedó de un cierre inesperado
        Files.deleteIfExists(ruta);

        servidor = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        servidor.bind(UnixDomainSocketAddress.of(ruta));
    }

    // Devuelve el puerto, útil si se pidió el 0
    public int escucharRed(InetSocketAddress direccion, Path certificado, String clave) throws IOException {

        SSLSocketFactory tls = Tls.delServidor(certificado);

        red = new ServerSocket();
        red.setReuseAddress(true);
        red.bind(direccion);

        Thread hilo = new Thread(() -> {
            try {
                while (true) {

                    Socket socket = red.accept();

                    try {
                        // Detecta equipos que se apagaron sin avisar
                        socket.setKeepAlive(true);
                        aceptar(Tls.aceptar(tls, socket, clave), socket.getInetAddress().getHostAddress(), cupoRed);
                    } catch (IOException | RuntimeException | Error e) {
                        descartar(socket, e);
                    }
                }
            } catch (IOException | RuntimeException | Error e) {
                if (!red.isClosed()) {
                    try {
                        System.err.println("La red dejó de atenderse: " + e.getMessage());
                    } finally {
                        Runtime.getRuntime().halt(2);
                    }
                }
            }
        }, "red");

        hilo.setDaemon(true);
        hilo.start();

        return red.getLocalPort();
    }

    // Atiende el socket local. Termina cuando se cierra
    public void atender() throws IOException {
        try {
            while (true) {
                SocketChannel socket = servidor.accept();

                try {
                    aceptar(new Canal(socket), origenLocal(socket), cupoLocal);
                } catch (IOException | RuntimeException | Error e) {
                    descartar(socket, e);
                }
            }
        } catch (ClosedChannelException e) {
            // Se llamó a close
        }
    }

    // El fallo de una conexión, como no tener memoria para atenderla, no debe detener a las demás
    private static void descartar(Closeable socket, Throwable error) {
        try (socket) {
            System.err.println("Conexión descartada: " + error);
        } catch (IOException e) {
            // Ya estaba cerrada
        }
    }

    // Con el usuario del sistema, donde se puede saber: si no, cualquiera del equipo bloquearía al administrador
    private static String origenLocal(SocketChannel socket) {
        try {
            return socket.supportedOptions().contains(ExtendedSocketOptions.SO_PEERCRED)
                    ? "local " + socket.getOption(ExtendedSocketOptions.SO_PEERCRED).user().getName() : "local";
        } catch (IOException e) {
            return "local";
        }
    }

    private void aceptar(Canal canal, String origen, Cupo cupo) throws IOException {

        if (!cupo.entrando().tryAcquire()) {
            canal.close();
            return;
        }

        if (entrando.merge(origen, 1, Integer::sum) > MAX_CONEXIONES) {
            dejarDeEntrar(origen, cupo);
            canal.close();
            return;
        }

        Thread hilo = new Thread(() -> {
            try (canal) {

                Entrada entrada;

                try {
                    entrada = entrar(canal, origen);
                } finally {
                    dejarDeEntrar(origen, cupo);
                }

                if (entrada == null) {
                    return;
                }

                if (!cupo.sesiones().tryAcquire()) {
                    canal.responder(new Canal.Respuesta(false, false,
                            "El servidor ya tiene " + MAX_CONEXIONES + " sesiones abiertas: inténtalo más tarde"));
                    return;
                }

                try {
                    atender(canal, entrada);
                } finally {
                    cupo.sesiones().release();
                }

            } catch (IOException e) {
                // El cliente se fue, o tardó demasiado: su sesión ya se cerró
            }
        }, "cliente");

        hilo.setDaemon(true);

        try {
            hilo.start();
        } catch (Error e) {
            // El sistema no da más hilos
            dejarDeEntrar(origen, cupo);
            throw e;
        }
    }

    private void dejarDeEntrar(String origen, Cupo cupo) {
        entrando.computeIfPresent(origen, (o, cantidad) -> cantidad == 1 ? null : cantidad - 1);
        cupo.entrando().release();
    }

    private record Entrada(Executor.Sesion sesion, boolean json) {
    }

    // Devuelve null si no inició sesión. Si la inició, falta responderle
    private Entrada entrar(Canal canal, String origen) throws IOException {

        String saludo = recibir(canal, true, Canal.MAX_CREDENCIAL);

        if (!saludo.equals(Canal.SALUDO_TEXTO) && !saludo.equals(Canal.SALUDO_JSON)) {

            canal.responder(new Canal.Respuesta(false, false,
                    "Versión de protocolo no compatible: el servidor usa GeraSQL/1. Actualiza el conector o el servidor"));

            // Usuario y contraseña ya venían detrás: cerrar sin leerlos podría descartar la respuesta
            recibir(canal, true, Canal.MAX_CREDENCIAL);
            recibir(canal, true, Canal.MAX_CREDENCIAL);
            return null;
        }

        for (int intento = 0; intento < MAX_INTENTOS; intento++) {

            String usuario = recibir(canal, true, Canal.MAX_CREDENCIAL).toUpperCase(Locale.ROOT);
            String password = recibir(canal, true, Canal.MAX_CREDENCIAL);

            Executor.Sesion sesion = autenticar(usuario, password.toCharArray(), origen);

            if (sesion != null) {
                return new Entrada(sesion, saludo.equals(Canal.SALUDO_JSON));
            }

            canal.responder(new Canal.Respuesta(false, false, ""));
        }

        return null;
    }

    private void atender(Canal canal, Entrada entrada) throws IOException {

        canal.responder(new Canal.Respuesta(true, false, ""));
        entrada.sesion().setJson(entrada.json());

        // Al cerrarse deshace la transacción que quedara abierta
        try (Executor.Sesion abierta = entrada.sesion()) {

            while (true) {

                String sql = recibir(canal, abierta.isEnTransaccion(), Canal.MAX_PETICION);
                Canal.Respuesta respuesta = ejecutar(canal, abierta, sql);

                // El sistema lo vuelve a iniciar, y al abrir se recupera del WAL
                if (executor.isFallido()) {
                    System.err.println("Error de escritura: el servidor se detiene");
                    Runtime.getRuntime().halt(2);
                }

                // Un cliente que no lee la respuesta no debe retener el turno de los demás
                conEspera(canal, () -> {
                    canal.responder(respuesta);
                    return null;
                });
            }
        }
    }

    private Canal.Respuesta ejecutar(Canal canal, Executor.Sesion sesion, String sql) throws IOException {
        try {

            // Un cliente que no lee no debe retener el turno de los demás ni una versión antigua de los datos
            sesion.execute(sql, parte -> {
                try {
                    conEspera(canal, () -> {
                        canal.enviarParte(parte);
                        return null;
                    });
                } catch (IOException e) {
                    throw new Desconectado(e);
                }
            });

            return new Canal.Respuesta(true, sesion.isEnTransaccion(), "");

        } catch (Desconectado e) {
            throw e.getCause();
        } catch (RuntimeException e) {
            return new Canal.Respuesta(false, sesion.isEnTransaccion(), String.valueOf(e.getMessage()));
        }
    }

    // El cliente se fue mientras se le enviaba el resultado
    private static class Desconectado extends UncheckedIOException {
        Desconectado(IOException e) {
            super(e);
        }
    }

    private String recibir(Canal canal, boolean limitado, int maximo) throws IOException {
        return limitado
                ? conEspera(canal, () -> canal.recibir(maximo))
                : canal.recibir(maximo);
    }

    private interface Operacion<T> {
        T hacer() throws IOException;
    }

    // Corta la conexión si la operación tarda demasiado
    private <T> T conEspera(Canal canal, Operacion<T> operacion) throws IOException {

        ScheduledFuture<?> cierre = reloj.schedule(() -> {
            canal.close();
            return null;
        }, espera.toMillis(), TimeUnit.MILLISECONDS);

        try {
            return operacion.hacer();
        } finally {
            cierre.cancel(false);
        }
    }

    private Executor.Sesion autenticar(String usuario, char[] password, String origen) {

        // Por origen: si no, cualquiera podría bloquear al administrador
        String quien = origen + " " + usuario;

        // Solo ocupa memoria: olvidarlo todo es preferible a crecer sin límite
        if (fallos.size() > 10_000) {
            fallos.clear();
        }

        Fallos anteriores = fallos.get(quien);

        if (anteriores != null && anteriores.cantidad() >= MAX_FALLOS) {

            if (System.nanoTime() - anteriores.ultimo() < CASTIGO.toNanos()) {
                return null;
            }

            fallos.remove(quien);
        }

        Executor.Sesion sesion = executor.abrirSesion(usuario, password);

        if (sesion != null) {
            fallos.remove(quien);
        } else {
            fallos.merge(quien, new Fallos(1, System.nanoTime()),
                    (a, b) -> new Fallos(a.cantidad() + 1, b.ultimo()));
            System.err.println("Inicio de sesión fallido desde " + origen);
        }

        return sesion;
    }

    @Override
    public void close() {
        try {
            servidor.close();

            if (red != null) {
                red.close();
            }

            Files.deleteIfExists(ruta);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            reloj.shutdownNow();
            executor.close();
        }
    }
}
