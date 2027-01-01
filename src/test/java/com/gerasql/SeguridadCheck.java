package com.gerasql;


import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Arrays;
import java.util.Base64;
import java.util.zip.GZIPInputStream;

// Transacciones, usuarios, cifrado y conversión de bases sin cifrar. Ejecutar main
public class SeguridadCheck {

    // Base creada con la versión sin cifrar: tabla viejo (id INT, password TEXT) con (1, 'uno'),
    // y un WAL pendiente que inserta (2, 'dos ñ')
    private static final String DB_V1 = "H4sIAAAAAAAA/+3ZzwpAQBDA4fWvXORZPMQmDiSSq3JxQSQP7gGY1b6BA4ffVzPTzFz2uk1aV4lSypVwJII203lpG8cu3HGQ7GVFIyVc+m075tWM/EZ3ZgYAAAAAAP5OvvnxeQlTpY++fhAAAAAAAHjtOe2b5O3TfAOeKDXnACAAAA==";
    private static final String WAL_V1 = "H4sIAAAAAAAA/3MPdzRkYGBgBGIG7SKJJCibiYGB//F/IADSn4F8XhAfSAswjIJRMApGwSgYBaNgFIyCUTAKRsEoGAWjYKgAcB8fRLCl5BcrHN4IYjKCCObSvHwAbeuAHhQQAAA=";

    private static Path db;
    private static Executor executor;

    // null si actúa el administrador que abrió el archivo
    private static Conexion sesion;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");

        try {
            db = carpeta.resolve("prueba.db");
            executor = SqlCheck.abrir(db);
            transacciones();
            usuarios();
            cifrado();
            ataques();
            conversion(carpeta.resolve("v1.db"));
        } finally {
            executor.close();
            try (var archivos = Files.list(carpeta)) {
                for (Path archivo : archivos.toList()) {
                    Files.delete(archivo);
                }
            }
            Files.delete(carpeta);
        }

        System.out.println("OK");
    }

    private static void transacciones() {

        sql("CREATE TABLE t (id INT, s TEXT)");
        sql("INSERT INTO t VALUES (1, 'uno')");

        // ROLLBACK deshace filas, páginas nuevas y tablas
        sql("BEGIN");
        for (int i = 10; i < 40; i++) {
            sql("INSERT INTO t VALUES (" + i + ", '" + "x".repeat(900) + "')");
        }
        sql("UPDATE t SET s = 'otro' WHERE id = 1");
        sql("CREATE TABLE temporal (id INT)");
        filas("SELECT s FROM t WHERE id = 1", "otro");
        sql("ROLLBACK");
        filas("SELECT * FROM t", "1\tuno");
        falla(IllegalArgumentException.class, "SELECT * FROM temporal");

        // Un error de validación no rompe la transacción
        sql("begin;");
        sql("INSERT INTO t VALUES (2, 'dos')");
        falla(IllegalArgumentException.class, "INSERT INTO t VALUES ('x', 'y')");
        falla(IllegalArgumentException.class, "BEGIN");
        falla(IllegalArgumentException.class, "CREATE USER x PASSWORD 'secreto-de-x'");
        sql("COMMIT");
        falla(IllegalArgumentException.class, "COMMIT");
        falla(IllegalArgumentException.class, "ROLLBACK");

        // Después de un ROLLBACK se puede seguir escribiendo en las mismas páginas
        sql("CREATE TABLE u (id INT)");
        sql("INSERT INTO u VALUES (7)");

        // Cerrar sin COMMIT pierde la transacción
        sql("BEGIN");
        sql("DELETE FROM t");
        executor.close();
        executor = SqlCheck.abrir(db);
        filas("SELECT id FROM t", "1", "2");
        filas("SELECT id FROM u", "7");
    }

    private static void usuarios() {

        falla(IllegalArgumentException.class, "CREATE USER ana PASSWORD 'once-letras'");
        sql("CREATE USER ana PASSWORD 'secreto-de-ana'");
        falla(IllegalArgumentException.class, "CREATE USER ANA PASSWORD 'secreto-de-ana'");
        falla(IllegalArgumentException.class, "DROP USER admin");
        falla(IllegalArgumentException.class, "GRANT SELECT ON nada TO ana");
        falla(IllegalArgumentException.class, "GRANT CREATE ON t TO ana");
        sql("GRANT SELECT, UPDATE ON t TO ana");
        sql("GRANT DELETE ON u TO ana");

        entrar("Ana", "secreto-de-ana");
        filas("SELECT id FROM t", "1", "2");
        sql("UPDATE t SET s = 'ana' WHERE id = 2");
        falla(SecurityException.class, "INSERT INTO t VALUES (3, 'x')");
        falla(SecurityException.class, "DELETE FROM t");
        falla(SecurityException.class, "SELECT * FROM u");
        falla(SecurityException.class, "DELETE FROM u WHERE id = 7");
        falla(SecurityException.class, "CREATE TABLE z (id INT)");
        falla(SecurityException.class, "CREATE USER z PASSWORD 'secreto-de-z' ADMIN");
        falla(SecurityException.class, "GRANT ALL ON u TO ana");
        falla(SecurityException.class, "ALTER USER admin PASSWORD 'robado-12345'");
        falla(SecurityException.class, "DROP USER admin");
        sql("ALTER USER ana PASSWORD 'secreto-nuevo' REPLACE 'secreto-de-ana'");

        comprobar(!puedeEntrar("ana", "secreto-de-ana"), "la contraseña anterior ya no sirve");
        comprobar(!puedeEntrar("nadie", "secreto-de-ana"), "usuario inexistente");
        entrar("ana", "secreto-nuevo");

        entrar("admin", "secreto-admin");
        sql("REVOKE UPDATE ON t FROM ana");
        entrar("ana", "secreto-nuevo");
        filas("SELECT s FROM t WHERE id = 2", "ana");
        falla(SecurityException.class, "UPDATE t SET s = 'x'");

        entrar("admin", "secreto-admin");
        sql("DROP USER ana");
        comprobar(!puedeEntrar("ana", "secreto-nuevo"), "usuario eliminado");
        entrar("admin", "secreto-admin");
    }

    private static void cifrado() throws Exception {

        sesion = null;

        sql("INSERT INTO t VALUES (50, 'TEXTO_MUY_RECONOCIBLE')");
        executor.close();

        byte[] bytes = Files.readAllBytes(db);
        String plano = new String(bytes, StandardCharsets.ISO_8859_1);

        comprobar(!plano.contains("RECONOCIBLE"), "los datos deben estar cifrados");
        comprobar(!plano.contains("secreto"), "las contraseñas no se guardan");

        // Alterar un bit de la página 3, la de t, se detecta: las dos anteriores son del registro
        int bloque = 4096 + 28;
        byte[] alterado = bytes.clone();
        alterado[4 * bloque + 100] ^= 1;
        Files.write(db, alterado);
        executor = SqlCheck.abrir(db);
        falla(IllegalStateException.class, "SELECT * FROM t");
        executor.close();

        // Intercambiar dos páginas también
        byte[] cruzado = bytes.clone();
        System.arraycopy(bytes, 2 * bloque, cruzado, 3 * bloque, bloque);
        System.arraycopy(bytes, 3 * bloque, cruzado, 2 * bloque, bloque);
        Files.write(db, cruzado);
        rechazada("páginas intercambiadas");

        Files.write(db, bytes);
        executor = SqlCheck.abrir(db);
        filas("SELECT s FROM t WHERE id = 50", "TEXTO_MUY_RECONOCIBLE");
    }

    // El sello se comprueba al abrir
    private static void rechazada(String caso) {
        try (Executor alterada = new Executor(db)) {
            alterada.iniciarSesion("admin", "secreto-admin".toCharArray());
        } catch (IllegalStateException e) {
            return;
        }
        throw new AssertionError("Debió rechazar: " + caso);
    }

    private static void ataques() throws Exception {

        // Una consulta enorme no tumba el programa ni la transacción
        sql("BEGIN");
        sql("INSERT INTO t VALUES (60, 'sigue')");
        falla(IllegalArgumentException.class, "SELECT * FROM t WHERE " + "(".repeat(200_000));
        falla(IllegalArgumentException.class, "SELECT * FROM t WHERE id = 1" + " OR id = 1".repeat(50_000));
        filas("SELECT s FROM t WHERE " + "(".repeat(100) + "id = 60" + ")".repeat(100), "sigue");
        sql("COMMIT");

        // Códigos de terminal: se muestran como '?', pero el dato guardado no cambia
        sql("INSERT INTO t VALUES (61, 'a\u001b[2Jb\u009b')");
        filas("SELECT s FROM t WHERE id = 61", "a?[2Jb?");
        filas("SELECT id FROM t WHERE s = 'a\u001b[2Jb\u009b'", "61");
        executor.close();

        // Encabezado manipulado: longitud del nombre (posición 8) e iteraciones (posición 33)
        byte[] bytes = Files.readAllBytes(db);

        for (int[] cambio : new int[][]{{4, Integer.MAX_VALUE}, {8, Integer.MAX_VALUE}, {8, -1}, {8, 4100}, {33, Integer.MAX_VALUE}, {33, -1}}) {

            byte[] alterado = bytes.clone();
            ByteBuffer.wrap(alterado).putInt(cambio[0], cambio[1]);
            Files.write(db, alterado);

            try {
                new Executor(db);
                throw new AssertionError("Debió rechazar el encabezado");
            } catch (IllegalStateException e) {
                // esperado
            }
        }

        Files.write(db, bytes);
        privado(db);
        executor = SqlCheck.abrir(db);
    }

    // En Linux, solo el dueño puede leer los archivos
    private static void privado(Path archivo) throws Exception {
        if (Files.getFileStore(archivo).supportsFileAttributeView("posix")) {
            String permisos = PosixFilePermissions.toString(Files.getPosixFilePermissions(archivo));
            comprobar(permisos.equals("rw-------"), archivo + " tiene permisos " + permisos);
        }
    }

    private static void conversion(Path v1) throws Exception {

        executor.close();
        Files.write(v1, descomprimir(DB_V1));
        Files.write(Path.of(v1 + "-wal"), descomprimir(WAL_V1));

        // Un primer intento con contraseña inválida no cambia nada
        executor = new Executor(v1);
        comprobar(executor.sinUsuarios(), "una base v1 no tiene usuarios");
        try {
            executor.crearAdministrador("admin", "corta".toCharArray());
            throw new AssertionError("Debió rechazar la contraseña");
        } catch (IllegalArgumentException e) {
            // esperado
        }

        Path respaldo = executor.crearAdministrador("admin", "secreto-admin".toCharArray());
        filas("SELECT * FROM viejo ORDER BY id", "1\tuno", "2\tdos ñ");
        executor.close();

        executor = SqlCheck.abrir(v1);
        filas("SELECT id, password FROM viejo ORDER BY id", "1\tuno", "2\tdos ñ");
        sql("INSERT INTO viejo VALUES (3, 'tres')");
        filas("SELECT id FROM viejo ORDER BY id", "1", "2", "3");

        // El archivo abierto está bloqueado para otras lecturas
        executor.close();

        privado(v1);
        privado(respaldo);

        byte[] copia = Files.readAllBytes(respaldo);
        comprobar(new String(copia, StandardCharsets.UTF_8).contains("dos ñ"), "el respaldo conserva los datos");
        comprobar(copia.length == 2 * 4096 && !Arrays.equals(copia, Files.readAllBytes(v1)), "respaldo intacto");
    }

    private static byte[] descomprimir(String base64) throws Exception {
        try (var entrada = new GZIPInputStream(new ByteArrayInputStream(Base64.getDecoder().decode(base64)))) {
            return entrada.readAllBytes();
        }
    }

    private static boolean puedeEntrar(String usuario, String password) {
        executor.close();
        executor = SqlCheck.abrir(db);
        sesion = executor.abrirSesion(usuario, password.toCharArray());
        return sesion != null;
    }

    private static void entrar(String usuario, String password) {
        comprobar(puedeEntrar(usuario, password), "no pudo entrar " + usuario);
    }

    private static String sql(String consulta) {
        return (sesion == null ? executor : sesion).execute(consulta);
    }

    private static void filas(String consulta, String... esperadas) {
        var actuales = sql(consulta).lines().skip(2).map(String::strip).toList();
        comprobar(actuales.equals(Arrays.asList(esperadas)), consulta + " devolvió " + actuales);
    }

    private static void falla(Class<? extends RuntimeException> tipo, String consulta) {
        try {
            sql(consulta);
        } catch (RuntimeException e) {
            if (tipo.isInstance(e)) {
                return;
            }
            throw e;
        }
        throw new AssertionError("Debió fallar: " + consulta);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
