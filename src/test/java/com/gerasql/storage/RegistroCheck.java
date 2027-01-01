package com.gerasql.storage;

import com.gerasql.Conexion;
import com.gerasql.Executor;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;

// Registro de consultas: qué se anota, quién lo ve, qué se oculta y qué pasa si se daña. Ejecutar main
public class RegistroCheck {

    private static final char[] ADMIN = "secreto-admin".toCharArray();
    private static final char[] ANA = "secreto-de-ana".toCharArray();

    public static void main(String[] args) throws Exception {

        ocultar();

        Path carpeta = Files.createTempDirectory("gerasql");

        try {
            contenido(carpeta.resolve("a.db"));
            servidor(carpeta);
            danos(carpeta.resolve("c.db"));
            limite(carpeta.resolve("d.db"));
            apagado(carpeta.resolve("e.db"));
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

    private static void apagado(Path db) throws Exception {
        try (Executor executor = new Executor(db)) {
            executor.crearAdministrador("admin", ADMIN);
            executor.execute("SELECT 111");
            Registro.activo = false;
            executor.execute("SELECT 222");
            Registro.activo = true;
            String anotado = executor.execute("SELECT CONSULTA FROM SYS_LOG");
            comprobar(anotado.contains("SELECT 111") && !anotado.contains("SELECT 222"), "apagado no debe anotar");
        }
    }

    private static void ocultar() {

        for (String sql : List.of(
                "CREATE USER x PASSWORD 'SECRETO''con comilla'",
                "alter  user x\npassword 'SECRETO'",
                "ALTER USER x PASWORD SECRETO",
                "CREATE USER x PASSWORD 'SECRETO",
                "UPDATE u SET password = 'SECRETO' WHERE id = 1",
                "SELECT DECRYPT(b, 'SECRETO') FROM t",
                "INSERT INTO t VALUES (Encrypt('SECRETO', 'x'))",
                "SELECT DECRYPT(b, 'SECRETO",
                "DECLARE k TEXT = 'SECRETO'; BEGIN SELECT '" + "z''".repeat(20_000) + "', DECRYPT(b, k) FROM t; END"
        )) {
            comprobar(!Registro.ocultar(sql).contains("SECRETO"), "no se ocultó: " + sql.substring(0, 25));
        }

        String normal = "SELECT 'it''s' FROM contrasenas WHERE encrypted = 1";
        comprobar(Registro.ocultar(normal).equals(normal), "no debía cambiar");
        comprobar(Registro.ocultar("x".repeat(50_000)).length() == 10_001, "no se recortó");
    }

    private static void contenido(Path db) throws Exception {

        Instant antes = Instant.now();

        try (Executor executor = abrir(db)) {

            executor.execute("CREATE TABLE t (id INT PRIMARY KEY)");
            executor.execute("INSERT INTO t VALUES (12345)");
            executor.execute("CREATE USER ana PASSWORD 'secreto-de-ana'");
            executor.execute("GRANT SELECT ON t TO ana");
            executor.execute("CREATE FUNCTION espia() RETURNS INT AS BEGIN RETURN (SELECT COUNT(*) FROM SYS_LOG); END");

            Conexion ana = executor.abrirSesion("ana", ANA);
            ana.execute("SELECT id FROM t WHERE id = 1 -- ñ".replace(" -- ñ", " OR 'ñ' = 'ñ'"));
            falla(SecurityException.class, () -> ana.execute("DELETE FROM t"));
            falla(IllegalArgumentException.class, () -> ana.execute("SELEC nada"));

            // Lo que se deshace también se anota
            executor.execute("BEGIN");
            executor.execute("DELETE FROM t");
            executor.execute("ROLLBACK");

            filas(executor, "SELECT consulta FROM SYS_LOG WHERE usuario = 'ANA' ORDER BY momento",
                    "SELECT id FROM t WHERE id = 1 OR 'ñ' = 'ñ'", "DELETE FROM t", "SELEC nada");
            filas(executor, "SELECT COUNT(*) FROM SYS_LOG WHERE usuario = 'ANA' AND error IS NOT NULL", "2");
            filas(executor, "SELECT consulta FROM SYS_LOG WHERE consulta LIKE 'CREATE USER%'", "CREATE USER ana ***");
            filas(executor, "SELECT COUNT(*) FROM SYS_LOG WHERE consulta IN ('BEGIN', 'DELETE FROM t', 'ROLLBACK')", "4");
            filas(executor, "SELECT COUNT(*) FROM SYS_LOG WHERE duracion_ms <= 0 OR momento < '" + antes + "' OR momento > NOW()", "0");

            // También dentro de una transacción
            executor.execute("BEGIN");
            comprobar(ultima(executor).equals("BEGIN"), "la última debía ser BEGIN");
            executor.execute("COMMIT");

            // Solo un administrador lo ve, y nadie lo cambia
            for (String tabla : List.of("SYS_LOG", "sys_log_llaves")) {
                falla(SecurityException.class, () -> ana.execute("SELECT * FROM " + tabla));
                falla(SecurityException.class, () -> ana.execute("EXPLAIN SELECT * FROM " + tabla));
                falla(SecurityException.class, () -> ana.execute("DO BEGIN FOR f IN (SELECT * FROM " + tabla + ") DO RAISE 'x'; END FOR; END"));
                falla(IllegalArgumentException.class, () -> executor.execute("GRANT SELECT ON " + tabla + " TO ana"));
                falla(IllegalArgumentException.class, () -> executor.execute("GRANT ALL ON public." + tabla + " TO ana"));
                falla(IllegalArgumentException.class, () -> executor.execute("DELETE FROM " + tabla));
                falla(IllegalArgumentException.class, () -> executor.execute("DROP TABLE " + tabla));
                falla(IllegalArgumentException.class, () -> executor.execute("CREATE INDEX i ON " + tabla + " (id)"));
            }

            falla(SecurityException.class, () -> ana.execute("SELECT espia()"));
            comprobar(!executor.execute("EXPORT DATABASE").contains("CREATE TABLE SYS_LOG"), "no debe exportarse");

            // Los jobs, a nombre de su dueño
            executor.execute("CREATE JOB limpia SCHEDULE '* * * * *' AS DELETE FROM t WHERE id < 0");
            executor.ejecutarJobs(Instant.now().plusSeconds(120));
            comprobar(ultima(executor).equalsIgnoreCase("JOB limpia"), "falta el job: " + ultima(executor));
        }

        String archivo = new String(Files.readAllBytes(Path.of(db + "-log1")), StandardCharsets.ISO_8859_1);
        comprobar(!archivo.contains("SELECT") && !archivo.contains("12345") && !archivo.contains("ANA"), "no está cifrado");

        // Sigue ahí al volver a abrir
        try (Executor executor = abrir(db)) {
            filas(executor, "SELECT COUNT(*) FROM SYS_LOG WHERE consulta = 'INSERT INTO t VALUES (12345)'", "1");
        }
    }

    // Al cambiar la clave maestra cambia también la del registro, y lo anterior se sigue leyendo
    private static void servidor(Path carpeta) throws Exception {

        Path db = carpeta.resolve("b.db");
        Path llave = carpeta.resolve("llave");

        try (Executor executor = abrir(db)) {
            executor.execute("SELECT 1");
            executor.crearLlaveServidor(llave);
            executor.execute("SELECT 2");
        }

        for (int vez = 0; vez < 2; vez++) {
            try (Executor executor = new Executor(db, carpeta.resolve("testigo"))) {

                executor.abrirConLlave(Files.readString(llave).toCharArray());
                Conexion admin = executor.abrirSesion("admin", ADMIN);

                if (vez == 0) {
                    admin.execute("ALTER USER admin PASSWORD 'secreto-admin' REPLACE 'secreto-admin'");
                    falla(IllegalArgumentException.class, () -> admin.execute("ALTER USER admin PASSWORD 'corta' REPLACE 'secreto-admin'"));
                    admin.execute("SELECT 3");
                }

                filas(admin, "SELECT COUNT(*) FROM SYS_LOG_LLAVES", "3");
                filas(admin, "SELECT consulta FROM SYS_LOG WHERE consulta LIKE 'SELECT _' ORDER BY momento",
                        "SELECT 1", "SELECT 2", "SELECT 3");
                filas(admin, "SELECT COUNT(*) FROM SYS_LOG WHERE consulta = '(anotación dañada)'", "0");
            }
        }
    }

    private static void danos(Path db) throws Exception {

        try (Executor executor = abrir(db)) {
            for (int i = 0; i < 5; i++) {
                executor.execute("SELECT " + i);
            }
        }

        Path log = Path.of(db + "-log1");
        byte[] bytes = Files.readAllBytes(log);

        // Una anotación a medias al final desaparece; una cambiada se ve
        byte[] cortado = Arrays.copyOf(bytes, bytes.length - 3);
        cortado[60] ^= 1;
        Files.write(log, cortado);

        try (Executor executor = abrir(db)) {
            filas(executor, "SELECT consulta FROM SYS_LOG", "(anotación dañada)", "SELECT 1", "SELECT 2", "SELECT 3");
            filas(executor, "SELECT COUNT(*) FROM SYS_LOG", "5");
        }

        // Sin el archivo se empieza otro
        Files.delete(log);

        try (Executor executor = abrir(db)) {
            filas(executor, "SELECT COUNT(*) FROM SYS_LOG", "0");
        }
    }

    // No crece sin fin, y conserva lo más reciente en orden
    private static void limite(Path db) throws Exception {

        long normal = Registro.maximo;
        Registro.maximo = 4000;

        try (Executor executor = abrir(db)) {

            for (int i = 100; i < 400; i++) {
                executor.execute("SELECT " + i);
            }

            List<String> consultas = leer(executor, "SELECT consulta FROM SYS_LOG");
            int primera = 400 - consultas.size();

            comprobar(consultas.size() > 30 && consultas.size() < 120, "quedan " + consultas.size());

            for (int i = 0; i < consultas.size(); i++) {
                comprobar(consultas.get(i).equals("SELECT " + (primera + i)), "orden: " + consultas.get(i));
            }

            comprobar(Files.size(Path.of(db + "-log1")) <= 4000 && Files.size(Path.of(db + "-log2")) <= 4000, "tamaño");

        } finally {
            Registro.maximo = normal;
        }

        try (Executor executor = abrir(db)) {
            comprobar(leer(executor, "SELECT consulta FROM SYS_LOG").contains("SELECT 399"), "se perdió la última");
        }
    }

    private static String ultima(Conexion conexion) {
        return leer(conexion, "SELECT consulta FROM SYS_LOG ORDER BY momento DESC LIMIT 1").get(0);
    }

    private static Executor abrir(Path db) {

        Executor executor = new Executor(db);

        if (executor.sinUsuarios()) {
            executor.crearAdministrador("admin", ADMIN);
        } else {
            comprobar(executor.iniciarSesion("admin", ADMIN), "no se pudo iniciar sesión");
        }

        return executor;
    }

    private static List<String> leer(Conexion conexion, String consulta) {
        return conexion.execute(consulta).lines().skip(2).map(String::strip).toList();
    }

    private static void filas(Conexion conexion, String consulta, String... esperadas) {
        List<String> actuales = leer(conexion, consulta);
        comprobar(actuales.equals(Arrays.asList(esperadas)), consulta + " devolvió " + actuales);
    }

    private static void falla(Class<? extends RuntimeException> tipo, Runnable accion) {
        try {
            accion.run();
        } catch (RuntimeException e) {
            comprobar(tipo.isInstance(e), "se esperaba " + tipo + " y fue " + e);
            return;
        }
        throw new AssertionError("Debió fallar con " + tipo);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
