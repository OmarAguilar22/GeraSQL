package com.gerasql;

import jdk.net.ExtendedSocketOptions;

import javax.net.ssl.SSLSocketFactory;
import java.io.Closeable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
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
import java.util.Arrays;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

// Único proceso con acceso al archivo. Escucha en un socket de Unix para los programas del mismo equipo,
// y opcionalmente en una dirección de red con TLS
public class Servidor implements AutoCloseable {

    // Sesiones a la vez, por la red y aparte desde el propio equipo. Solo lo decide quien arranca el programa
    private static final int MAX_CONEXIONES = conexiones(System.getenv("GERASQL_CONEXIONES"));

    // Conexiones que aún no iniciaron sesión. Si llegan más, se cierra la que lleva más tiempo
    private static final int MAX_ENTRANDO = 200;

    // Cada origen tiene fichas: conectarse gasta una, iniciar sesión la devuelve y cada FICHA se recupera otra
    private static final int MAX_FICHAS = 50;
    private static final long FICHA = Duration.ofSeconds(1).toNanos();

    private static final int MAX_INTENTOS = 3;

    static int conexiones(String texto) {

        if (texto == null || texto.isBlank()) {
            return 50;
        }

        if (!texto.strip().matches("[1-9][0-9]{0,4}")) {
            throw new IllegalArgumentException("GERASQL_CONEXIONES debe ser un número de 1 a 99999");
        }

        return Integer.parseInt(texto.strip());
    }

    // Tras varias contraseñas malas seguidas, el usuario espera
    private static final int MAX_FALLOS = 5;
    private static final Duration CASTIGO = Duration.ofMinutes(1);

    private record Fallos(int cantidad, long ultimo) {
    }

    private final Executor executor;
    private final Path ruta;
    private final Duration espera;
    private final ServerSocketChannel servidor;

    // Las direcciones de red que se atienden
    private final List<ServerSocket> redes = new CopyOnWriteArrayList<>();

    private record Cupo(Set<Closeable> entrando, Semaphore sesiones) {
        Cupo() {
            this(Collections.synchronizedSet(new LinkedHashSet<>()), new Semaphore(MAX_CONEXIONES));
        }
    }

    // Aparte: quien llene el de la red no impide entrar desde el propio equipo
    private final Cupo cupoLocal = new Cupo();
    private final Cupo cupoRed = new Cupo();

    // Cuándo volverá a tener todas sus fichas cada origen
    private final Map<String, Long> fichas = new ConcurrentHashMap<>();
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

        return escuchar(direccion, (socket, origen) -> {
            Canal canal = Tls.aceptar(tls, socket, clave);
            aceptar(canal, origen, cupoRed, () -> conversar(canal, origen));
        });
    }

    // Para los programas hechos para PostgreSQL. Devuelve el puerto
    public int escucharPostgres(InetSocketAddress direccion, Path certificado) throws IOException {

        SSLSocketFactory tls = Tls.delServidor(certificado);

        return escuchar(direccion, (socket, origen) -> {

            Postgres conexion = new Postgres(this, socket, tls);

            aceptar(conexion, origen, cupoRed, () -> {

                Executor.Sesion sesion = conexion.entrar(origen);

                return sesion == null ? null : hayLugar -> {
                    try (sesion) {
                        if (hayLugar) {
                            conexion.atender();
                        } else {
                            conexion.rechazar("53300", LLENO);
                        }
                    }
                };
            });
        });
    }

    private interface Recepcion {
        void recibir(Socket socket, String origen) throws IOException;
    }

    private int escuchar(InetSocketAddress direccion, Recepcion recepcion) throws IOException {

        ServerSocket red = new ServerSocket();
        redes.add(red);
        red.setReuseAddress(true);
        red.bind(direccion);

        Thread hilo = new Thread(() -> {
            try {
                while (true) {

                    Socket socket = red.accept();

                    try {
                        // Detecta equipos que se apagaron sin avisar
                        socket.setKeepAlive(true);
                        recepcion.recibir(socket, origenRed(socket.getInetAddress()));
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
                    Canal canal = new Canal(socket);
                    String origen = origenLocal(socket);
                    aceptar(canal, origen, cupoLocal, () -> conversar(canal, origen));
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

    // En IPv6, quien tiene una dirección suele tener las 2^64 de su red
    private static String origenRed(InetAddress direccion) throws IOException {

        byte[] bytes = direccion.getAddress();

        return bytes.length == 4 || direccion.isLinkLocalAddress() ? direccion.getHostAddress()
                : InetAddress.getByAddress(Arrays.copyOf(Arrays.copyOf(bytes, 8), 16)).getHostAddress() + "/64";
    }

    private boolean gastarFicha(String origen) {

        long ahora = System.nanoTime();

        // Quien ya las tiene todas no hace falta recordarlo
        if (fichas.size() > 10_000) {
            fichas.values().removeIf(lleno -> lleno - ahora <= 0);
        }

        long lleno = fichas.merge(origen, ahora + FICHA, (antes, nuevo) -> Math.max(antes, ahora) + FICHA);

        if (lleno - ahora <= MAX_FICHAS * FICHA) {
            return true;
        }

        devolverFicha(origen);
        return false;
    }

    private void devolverFicha(String origen) {
        fichas.computeIfPresent(origen, (o, lleno) -> lleno - FICHA);
    }

    // Lo que pasa después de identificarse, si queda lugar para otra sesión
    private interface Atencion {
        void atender(boolean hayLugar) throws IOException;
    }

    private static final String LLENO = "El servidor ya tiene " + MAX_CONEXIONES + " sesiones abiertas: inténtalo más tarde";

    private Atencion conversar(Canal canal, String origen) throws IOException {

        Entrada entrada = entrar(canal, origen);

        return entrada == null ? null : hayLugar -> {
            if (hayLugar) {
                atender(canal, entrada);
            } else {
                canal.responder(new Canal.Respuesta(false, false, LLENO));
            }
        };
    }

    // entrar devuelve null si no se identificó
    private void aceptar(Closeable canal, String origen, Cupo cupo, Operacion<Atencion> entrar) throws IOException {

        if (!gastarFicha(origen)) {
            canal.close();
            return;
        }

        Closeable antigua = null;

        synchronized (cupo.entrando()) {

            if (cupo.entrando().size() >= MAX_ENTRANDO) {
                Iterator<Closeable> primera = cupo.entrando().iterator();
                antigua = primera.next();
                primera.remove();
            }

            cupo.entrando().add(canal);
        }

        Thread hilo = new Thread(() -> {
            try (canal) {

                Atencion atencion;

                try {
                    atencion = entrar.hacer();
                } finally {
                    cupo.entrando().remove(canal);
                }

                if (atencion == null) {
                    return;
                }

                devolverFicha(origen);

                if (!cupo.sesiones().tryAcquire()) {
                    atencion.atender(false);
                    return;
                }

                try {
                    atencion.atender(true);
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
            cupo.entrando().remove(canal);
            throw e;
        }

        if (antigua != null) {
            antigua.close();
        }
    }

    private record Entrada(Executor.Sesion sesion, String saludo) {
    }

    // Devuelve null si no inició sesión. Si la inició, falta responderle
    private Entrada entrar(Canal canal, String origen) throws IOException {

        String saludo = recibir(canal, true, Canal.MAX_CREDENCIAL);

        if (!Set.of(Canal.SALUDO_TEXTO, Canal.SALUDO_JSON, Canal.SALUDO_REPLICA).contains(saludo)) {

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
                return new Entrada(sesion, saludo);
            }

            canal.responder(new Canal.Respuesta(false, false, ""));
        }

        return null;
    }

    private void atender(Canal canal, Entrada entrada) throws IOException {

        if (entrada.saludo().equals(Canal.SALUDO_REPLICA)) {
            copiar(canal, entrada.sesion());
            return;
        }

        canal.responder(new Canal.Respuesta(true, false, ""));
        entrada.sesion().setJson(entrada.saludo().equals(Canal.SALUDO_JSON));

        // Al cerrarse deshace la transacción que quedara abierta
        try (Executor.Sesion abierta = entrada.sesion()) {

            while (true) {

                String sql = recibir(canal, abierta.isEnTransaccion(), Canal.MAX_PETICION);
                Canal.Respuesta respuesta = ejecutar(canal, abierta, sql);

                comprobarDisco();

                // Un cliente que no lee la respuesta no debe retener el turno de los demás
                conEspera(canal, () -> {
                    canal.responder(respuesta);
                    return null;
                });
            }
        }
    }

    // El sistema lo vuelve a iniciar, y al abrir se recupera del WAL
    void comprobarDisco() {
        if (executor.isFallido()) {
            System.err.println("Error de escritura: el servidor se detiene");
            Runtime.getRuntime().halt(2);
        }
    }

    private void copiar(Canal canal, Executor.Sesion sesion) throws IOException {
        try (sesion) {

            sesion.exigirAdmin();
            canal.responder(new Canal.Respuesta(true, false, ""));

            Replica.enviar(sesion, executor.getPager(), canal, accion -> conEspera(canal, () -> {
                accion.hacer();
                return null;
            }));

        } catch (SecurityException e) {
            canal.responder(new Canal.Respuesta(false, false, e.getMessage()));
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

    interface Operacion<T> {
        T hacer() throws IOException;
    }

    // Corta la conexión si la operación tarda demasiado
    <T> T conEspera(Closeable canal, Operacion<T> operacion) throws IOException {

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

    Executor.Sesion autenticar(String usuario, char[] password, String origen) {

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

            for (ServerSocket red : redes) {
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
