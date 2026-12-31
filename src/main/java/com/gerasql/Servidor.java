package com.gerasql;

import javax.net.ssl.SSLSocketFactory;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.ServerSocketChannel;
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

    private final Semaphore conexiones = new Semaphore(MAX_CONEXIONES);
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

                    // Detecta equipos que se apagaron sin avisar
                    socket.setKeepAlive(true);
                    aceptar(Tls.aceptar(tls, socket, clave), socket.getInetAddress().getHostAddress());
                }
            } catch (IOException e) {
                if (!red.isClosed()) {
                    System.err.println("La red dejó de atenderse: " + e.getMessage());
                    Runtime.getRuntime().halt(2);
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
                aceptar(new Canal(servidor.accept()), "local");
            }
        } catch (ClosedChannelException e) {
            // Se llamó a close
        }
    }

    private void aceptar(Canal canal, String origen) throws IOException {

        if (!conexiones.tryAcquire()) {
            canal.close();
            return;
        }

        Thread hilo = new Thread(() -> {
            try (canal) {
                atender(canal, origen);
            } catch (IOException e) {
                // El cliente se fue, o tardó demasiado: su sesión ya se cerró
            } finally {
                conexiones.release();
            }
        }, "cliente");

        hilo.setDaemon(true);
        hilo.start();
    }

    private void atender(Canal canal, String origen) throws IOException {

        String saludo = recibir(canal, true, Canal.MAX_CREDENCIAL);

        if (!saludo.equals(Canal.SALUDO_TEXTO) && !saludo.equals(Canal.SALUDO_JSON)) {

            canal.responder(new Canal.Respuesta(false, false,
                    "Versión de protocolo no compatible: el servidor usa GeraSQL/1. Actualiza el conector o el servidor"));

            // Usuario y contraseña ya venían detrás: cerrar sin leerlos podría descartar la respuesta
            recibir(canal, true, Canal.MAX_CREDENCIAL);
            recibir(canal, true, Canal.MAX_CREDENCIAL);
            return;
        }

        Executor.Sesion sesion = null;

        for (int intento = 0; intento < MAX_INTENTOS && sesion == null; intento++) {

            String usuario = recibir(canal, true, Canal.MAX_CREDENCIAL).toUpperCase(Locale.ROOT);
            String password = recibir(canal, true, Canal.MAX_CREDENCIAL);

            sesion = autenticar(usuario, password.toCharArray(), origen);
            canal.responder(new Canal.Respuesta(sesion != null, false, ""));
        }

        if (sesion == null) {
            return;
        }

        sesion.setJson(saludo.equals(Canal.SALUDO_JSON));

        // Al cerrarse deshace la transacción que quedara abierta
        try (Executor.Sesion abierta = sesion) {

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
