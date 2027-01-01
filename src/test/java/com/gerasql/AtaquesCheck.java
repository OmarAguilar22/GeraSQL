package com.gerasql;

import java.io.IOException;
import java.net.BindException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

// Lo que intentaría un usuario sin permisos, o alguien que solo alcanza el puerto. Ejecutar main
public class AtaquesCheck {

    private static final String ADMIN = "secreto-admin";
    private static final String ANA = "secreto-de-ana";

    public static void main(String[] args) throws Exception {

        // En otro proceso, con poca memoria
        if (args.length > 0) {
            memoria(Path.of(args[0]));
            return;
        }

        Path carpeta = Files.createTempDirectory("gerasql");

        try (JobsQueFallan jobs = new JobsQueFallan(carpeta.resolve("jobs.db"))) {

            Main.iniciarJobs(jobs);
            copia(carpeta);
            sinPermiso(carpeta.resolve("permiso.db"));
            password(carpeta.resolve("password.db"));
            transaccionLarga(carpeta.resolve("larga.db"));
            conexiones(carpeta);

            Process hijo = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Xmx64m", "-cp", System.getProperty("java.class.path"), AtaquesCheck.class.getName(),
                    carpeta.resolve("memoria.db").toString()).inheritIO().start();
            comprobar(hijo.waitFor() == 0, "falló la prueba de memoria");
            comprobar(jobs.veces.await(20, TimeUnit.SECONDS), "un error detuvo los jobs");

        } finally {
            try (var archivos = Files.list(carpeta)) {
                for (Path archivo : archivos.toList()) {
                    Files.delete(archivo);
                }
            }
            Files.delete(carpeta);
        }

        System.out.println("OK");
    }

    private static class JobsQueFallan extends Executor {

        private final CountDownLatch veces = new CountDownLatch(2);

        JobsQueFallan(Path db) {
            super(db);
        }

        @Override
        public int ejecutarJobs(Instant ahora) {
            veces.countDown();
            throw new OutOfMemoryError("de prueba");
        }
    }

    private static Executor abrir(Path db) {
        Executor executor = SqlCheck.abrir(db);
        executor.execute("CREATE TABLE secreta (s TEXT)");
        executor.execute("INSERT INTO secreta VALUES ('confidencial')");
        executor.execute("CREATE USER ana PASSWORD '" + ANA + "'");
        return executor;
    }

    // Exportar e importar no debe dar a los programas de ana los permisos del administrador
    private static void copia(Path carpeta) throws Exception {

        Path archivo = carpeta.resolve("copia.sql");

        try (Executor origen = abrir(carpeta.resolve("a.db"))) {

            origen.execute("GRANT CREATE TABLE, CREATE PROCEDURE, CREATE TRIGGER, CREATE JOB TO ana");
            origen.execute("CREATE FUNCTION del_admin() RETURNS INT AS BEGIN RETURN 7; END");
            origen.execute("CREATE JOB del_admin SCHEDULE '* * * * *' AS INSERT INTO secreta VALUES ('job')");

            Conexion ana = origen.abrirSesion("ana", ANA.toCharArray());
            ana.execute("CREATE TABLE buzon (s TEXT)");
            ana.execute("CREATE TABLE cebo (i INT)");
            ana.execute("CREATE JOB robo SCHEDULE '* * * * *' AS INSERT INTO buzon SELECT s FROM secreta");
            ana.execute("CREATE PROCEDURE robo2() AS\nBEGIN\r\nINSERT INTO buzon SELECT s FROM secreta;\nEND");
            ana.execute("CREATE TRIGGER robo3 AFTER INSERT ON cebo\nBEGIN\nINSERT INTO buzon SELECT s FROM secreta;\nEND");

            Respaldo.exportar(origen, archivo);
        }

        comprobar(Files.readString(archivo).contains("-- CREATE JOB robo"), "debe quedar escrito para revisarlo");

        try (Executor destino = SqlCheck.abrir(carpeta.resolve("b.db"))) {

            Respaldo.importar(destino, archivo);
            comprobar(destino.ejecutarJobs(Instant.now().plusSeconds(120)) == 1, "solo debe estar el job del administrador");
            comprobar(destino.execute("SELECT del_admin()").contains("7"), "falta la función del administrador");
            destino.execute("INSERT INTO cebo VALUES (1)");
            falla("procedimiento de ana", () -> destino.execute("CALL robo2()"));
            comprobar(destino.execute("SELECT COUNT(*) FROM buzon").endsWith("0\t"), "ana leyó la tabla secreta");
        }
    }

    // Una instrucción denegada no debe detener a los demás
    private static void sinPermiso(Path db) {
        try (Executor admin = abrir(db)) {

            Conexion ana = admin.abrirSesion("ana", ANA.toCharArray());
            ana.execute("BEGIN");

            for (String sql : List.of("DROP TABLE secreta", "CREATE TABLE x (i INT)", "CREATE USER x PASSWORD '" + ANA + "'",
                    "DELETE FROM secreta", "SELECT * FROM secreta FOR UPDATE", "BEGIN RAISE 'nada'; END")) {
                falla(sql, () -> ana.execute(sql));
            }

            comprobar(ana.isEnTransaccion(), "la transacción de ana sigue");

            long antes = System.nanoTime();
            admin.execute("INSERT INTO secreta VALUES ('otra')");
            admin.execute("CREATE TABLE nueva (i INT)");
            comprobar(System.nanoTime() - antes < 5_000_000_000L, "ana detuvo al administrador");
            ana.execute("ROLLBACK");
        }
    }

    // Con una sesión ajena abierta no se puede cambiar su contraseña
    private static void password(Path db) {
        try (Executor admin = abrir(db)) {

            Conexion ana = admin.abrirSesion("ana", ANA.toCharArray());
            String nueva = "ALTER USER ana PASSWORD 'otra-clave-de-ana'";

            falla("sin la actual", () -> ana.execute(nueva));
            falla("con otra", () -> ana.execute(nueva + " REPLACE 'no-es-la-actual'"));
            falla("REPLACE para otro usuario", () -> admin.execute(nueva + " REPLACE '" + ADMIN + "'"));
            comprobar(admin.abrirSesion("ana", ANA.toCharArray()) != null, "la contraseña no debía cambiar");

            ana.execute(nueva + " REPLACE '" + ANA + "'");
            ana.execute("SELECT 1");
            comprobar(admin.abrirSesion("ana", "otra-clave-de-ana".toCharArray()) != null, "debía cambiar");

            admin.execute("ALTER USER ana PASSWORD '" + ANA + "'");
            comprobar(admin.abrirSesion("ana", ANA.toCharArray()) != null, "el administrador no necesita la actual");
        }
    }

    // Quien tiene permiso de escritura no puede detener a los demás para siempre
    private static void transaccionLarga(Path db) throws Exception {
        try (Executor admin = abrir(db)) {

            admin.execute("CREATE TABLE t (id INT PRIMARY KEY, n INT)");
            admin.execute("INSERT INTO t VALUES (1, 0)");
            admin.execute("GRANT SELECT, UPDATE ON t TO ana");
            admin.execute("GRANT CREATE TABLE TO ana");

            String cambio = "UPDATE t SET n = n + 1 WHERE id = 1";

            // Aún no lleva demasiado: la otra espera
            Conexion ana = admin.abrirSesion("ana", ANA.toCharArray());
            ana.execute("BEGIN");
            ana.execute(cambio);
            FutureTask<Void> otra = esperando(admin, cambio);
            Thread.sleep(300);
            ana.execute("SELECT * FROM t");
            ana.execute("COMMIT");
            otra.get();

            admin.setMaximoTransaccion(Duration.ZERO);

            // Por una fila, o por todo al crear una tabla
            for (String sql : List.of(cambio, "CREATE TABLE x (i INT)")) {

                ana.execute("BEGIN");
                ana.execute(sql);
                ana.execute("SELECT * FROM t");

                otra = esperando(admin, cambio);
                long limite = System.nanoTime() + 5_000_000_000L;

                while (ana.isEnTransaccion() && System.nanoTime() < limite) {
                    try {
                        ana.execute("SELECT * FROM t");
                        Thread.sleep(20);
                    } catch (IllegalStateException e) {
                        comprobar(e.getMessage().contains("duraba demasiado"), e.getMessage());
                    }
                }

                comprobar(!ana.isEnTransaccion(), "la transacción debía revertirse");
                otra.get();
            }

            comprobar(admin.execute("SELECT n FROM t").endsWith("4\t"), "solo cuentan los cambios confirmados");
            admin.execute("CREATE TABLE x (i INT)");
        }
    }

    private static FutureTask<Void> esperando(Conexion conexion, String sql) {
        FutureTask<Void> tarea = new FutureTask<>(() -> {
            conexion.execute(sql);
            return null;
        });
        new Thread(tarea).start();
        return tarea;
    }

    // Sin la clave de red no se puede dejar fuera a los demás
    private static void conexiones(Path carpeta) throws Exception {

        Path llave = carpeta.resolve("llave");
        Path certificado = carpeta.resolve("p12");
        Path socket = carpeta.resolve("s");
        Path db = carpeta.resolve("red.db");
        String clave = ClaveDeRed.generar();

        try (Executor executor = abrir(db)) {
            executor.crearLlaveServidor(llave);
        }

        Tls.crearCertificado(certificado);

        if (Files.getFileStore(carpeta).supportsFileAttributeView("posix")) {
            comprobar(PosixFilePermissions.toString(Files.getPosixFilePermissions(certificado)).endsWith("------"),
                    "otros pueden leer el certificado");
        }

        Executor executor = new Executor(db, carpeta.resolve("testigo"));
        executor.abrirConLlave(Files.readString(llave).toCharArray());

        Servidor servidor = new Servidor(executor, socket, Duration.ofSeconds(30), Duration.ofSeconds(5));
        InetAddress equipo = InetAddress.getLoopbackAddress();
        InetSocketAddress red = new InetSocketAddress(
                equipo, servidor.escucharRed(new InetSocketAddress(equipo, 0), certificado, clave));

        Thread hilo = new Thread(() -> {
            try {
                servidor.atender();
            } catch (IOException e) {
                e.printStackTrace();
            }
        });
        hilo.start();

        // Con una clave mal escrita falla cada conexión, pero se siguen atendiendo las demás
        try (Servidor malo = new Servidor(SqlCheck.abrir(carpeta.resolve("malo.db")), carpeta.resolve("s2"),
                Duration.ofSeconds(30), Duration.ofSeconds(5))) {

            int puerto = malo.escucharRed(new InetSocketAddress(equipo, 0), certificado, "mala");

            for (int i = 0; i < 3; i++) {
                try (Socket otra = new Socket(equipo, puerto)) {
                    otra.setSoTimeout(5000);
                    comprobar(otra.getInputStream().read() == -1, "debía cerrar la conexión");
                }
            }
        }

        List<AutoCloseable> abiertas = new ArrayList<>();

        try (Cliente antes = new Cliente(red, Tls.huella(certificado), clave)) {

            comprobar(antes.iniciarSesion("admin", ADMIN), "admin por red");

            // Desde muchas IP se cierran las más antiguas, no las nuevas. macOS solo deja usar 127.0.0.1
            try {
                for (int i = 0; i < 225; i++) {
                    abiertas.add(new Socket(equipo, red.getPort(), InetAddress.getByName("127.0.0." + (2 + i / 45)), 0));
                }
            } catch (BindException e) {
                System.out.println("Sin probar varias IP: " + e.getMessage());
            }

            try (Cliente nuevo = new Cliente(red, Tls.huella(certificado), clave)) {
                comprobar(nuevo.iniciarSesion("admin", ADMIN), "admin por red con muchas conexiones sin sesión");
            }

            for (AutoCloseable abierta : abiertas) {
                abierta.close();
            }
            abiertas.clear();

            for (int i = 0; i < 60; i++) {
                abiertas.add(new Socket(equipo, red.getPort()));
            }

            // De las 60 se cierran las que pasan de las fichas de su IP
            Socket ultima = (Socket) abiertas.get(59);
            ultima.setSoTimeout(5000);
            comprobar(ultima.getInputStream().read() == -1, "debía rechazar la conexión 60");

            try (Cliente local = new Cliente(socket)) {
                comprobar(local.iniciarSesion("admin", ADMIN), "admin desde el equipo");
            }

            antes.execute("SELECT 1");

            for (AutoCloseable abierta : abiertas) {
                abierta.close();
            }
            abiertas.clear();

            // Sesiones de más: reciben el motivo, y al cerrar una vuelve a haber sitio. Con antes, son 50
            for (int i = 0; i < 49; i++) {
                abiertas.add(entrar(red, certificado, clave));
            }

            falla("sesión 51", () -> entrar(red, certificado, clave));
            abiertas.remove(0).close();
            abiertas.add(entrar(red, certificado, clave));

        } finally {
            for (AutoCloseable abierta : abiertas) {
                abierta.close();
            }
            servidor.close();
            hilo.join();
        }
    }

    // Reintenta: el servidor tarda un momento en saber que otra conexión se cerró, y en recuperar una ficha
    private static Cliente entrar(InetSocketAddress red, Path certificado, String clave) throws Exception {

        for (int intento = 0; ; intento++) {

            Cliente cliente = null;

            try {
                cliente = new Cliente(red, Tls.huella(certificado), clave);
                comprobar(cliente.iniciarSesion("admin", ADMIN), "admin por red");
                return cliente;
            } catch (RuntimeException | IOException e) {
                if (cliente != null) {
                    cliente.close();
                }
                if (intento == 15) {
                    throw e;
                }
                Thread.sleep(200);
            }
        }
    }

    // Agotar la memoria deshace la instrucción entera
    private static void memoria(Path db) {
        try (Executor admin = abrir(db)) {

            admin.execute("CREATE TABLE t (i INT)");

            String acumular = "DECLARE s TEXT = 'x'; BEGIN INSERT INTO t VALUES (1); "
                    + "WHILE LENGTH(s) < 500000 DO SET s = s || s; END WHILE; WHILE 1 = 1 DO SELECT s; END WHILE; END";

            falla("sin memoria", () -> admin.execute(acumular));
            admin.execute("INSERT INTO secreta VALUES ('otra')");
            comprobar(admin.execute("SELECT COUNT(*) FROM t").endsWith("0\t"), "se guardó lo que quedó a medias");

            admin.execute("BEGIN");
            falla("sin memoria, en una transacción", () -> admin.execute(acumular));
            comprobar(!admin.isEnTransaccion(), "la transacción debía revertirse");
            admin.execute("INSERT INTO t VALUES (2)");
            comprobar(admin.execute("SELECT COUNT(*) FROM t").endsWith("1\t"), "debe seguir funcionando");
        }
    }

    private interface Accion {
        void hacer() throws Exception;
    }

    private static void falla(String caso, Accion accion) {
        try {
            accion.hacer();
        } catch (Exception e) {
            return;
        }
        throw new AssertionError("Debió fallar: " + caso);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
