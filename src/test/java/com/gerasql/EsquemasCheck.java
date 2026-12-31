package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

// Esquemas, bloques anónimos y bucles. Ejecutar main
public class EsquemasCheck {

    private static Conexion conexion;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");

        try {

            try (Executor executor = SqlCheck.abrir(carpeta.resolve("a.db"))) {
                conexion = executor;
                bloques();
                esquemas();
                permisos(executor);
                Respaldo.exportar(executor, carpeta.resolve("copia.sql"));
            }

            try (Executor executor = SqlCheck.abrir(carpeta.resolve("a.db"))) {
                conexion = executor;
                filas("SELECT nombre FROM ventas.clientes ORDER BY id", "Ana", "Luis");
            }

            try (Executor executor = SqlCheck.abrir(carpeta.resolve("b.db"))) {
                conexion = executor;
                Respaldo.importar(executor, carpeta.resolve("copia.sql"));
                filas("SELECT nombre FROM ventas.clientes ORDER BY id", "Ana", "Luis");
                falla("INSERT INTO ventas.pedidos VALUES (9, 77)");
                Respaldo.exportar(executor, carpeta.resolve("copia2.sql"));
                comprobar(Files.readString(carpeta.resolve("copia.sql"))
                        .equals(Files.readString(carpeta.resolve("copia2.sql"))), "la segunda copia es distinta");
            }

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

    private static void bloques() {

        sql("CREATE TABLE n (i INT, j INT)");

        sql("DO BEGIN FOR i IN 1..10 DO INSERT INTO n VALUES (i, i * i); END FOR; END");
        filas("SELECT COUNT(*), SUM(j) FROM n", "10\t385");

        // Límites con variables, sin vueltas y anidados: la variable se vuelve a crear en cada uno
        sql("DECLARE a INT = 2; DECLARE b INT = 4; BEGIN DELETE FROM n; FOR i IN a..b DO FOR j IN i..a + 1 DO "
                + "INSERT INTO n VALUES (i, j); END FOR; END FOR; FOR i IN 5..1 DO RAISE 'no'; END FOR; "
                + "FOR i IN -1..(0) DO INSERT INTO n VALUES (i, NULL); END FOR; END;");
        filas("SELECT i, j FROM n ORDER BY i, j", "-1\tNULL", "0\tNULL", "2\t2", "2\t3", "3\t3");
        sql("DO BEGIN FOR i IN 2147483646..2147483647 DO INSERT INTO n VALUES (i, 0); END FOR; END");
        filas("SELECT COUNT(*) FROM n WHERE j = 0", "2");

        // DECLARE una sola vez para varias variables, y WHILE
        String salida = sql("DECLARE x INT = 0; total INT = 0; BEGIN WHILE x < 5 DO SET x = x + 1; "
                + "SET total = total + x; END WHILE; SELECT total; END");
        comprobar(salida.contains("15\t") && salida.endsWith("Bloque ejecutado"), salida);

        // FOR sobre una consulta sigue igual
        sql("DO BEGIN FOR f IN (SELECT i FROM n WHERE j = 0) DO DELETE FROM n WHERE i = f.i; END FOR; END");
        filas("SELECT COUNT(*) FROM n", "5");

        // Si falla, no queda nada de lo que hizo
        falla("DO BEGIN DELETE FROM n; RAISE 'error'; END");
        filas("SELECT COUNT(*) FROM n", "5");

        sql("BEGIN");
        sql("DO BEGIN DELETE FROM n; END");
        sql("ROLLBACK");
        filas("SELECT COUNT(*) FROM n", "5");

        falla("DO BEGIN FOR i IN NULL..3 DO DELETE FROM n; END FOR; END");
        falla("DO BEGIN FOR i IN 1..2.5 DO DELETE FROM n; END FOR; END");
        falla("DO BEGIN CREATE TABLE z (i INT); END");
        falla("DO BEGIN DECLARE i INT = 1; FOR i IN 1..2 DO DELETE FROM n; END FOR; END");
        falla("DO BEGIN DELETE FROM n;");
        falla("DECLARE x INT = 0;");
    }

    private static void esquemas() {

        falla("CREATE TABLE ventas.clientes (id INT)");
        sql("CREATE SCHEMA ventas");
        sql("CREATE SCHEMA compras");
        falla("CREATE SCHEMA Ventas");
        falla("CREATE SCHEMA public");

        sql("CREATE TABLE ventas.clientes (id INT PRIMARY KEY, nombre TEXT UNIQUE)");
        sql("CREATE TABLE ventas.pedidos (id INT PRIMARY KEY, cliente INT REFERENCES ventas.clientes(id))");
        sql("CREATE TABLE compras.clientes (id INT PRIMARY KEY, nombre TEXT)");
        sql("CREATE TABLE clientes (id INT PRIMARY KEY, nombre TEXT)");
        sql("CREATE INDEX por_cliente ON ventas.pedidos (cliente)");
        falla("CREATE TABLE VENTAS.CLIENTES (id INT)");

        sql("INSERT INTO ventas.clientes VALUES (1, 'Ana')");
        sql("INSERT INTO Ventas.Clientes VALUES (2, 'Eva')");
        sql("INSERT INTO compras.clientes VALUES (1, 'Proveedor')");
        sql("INSERT INTO public.clientes VALUES (1, 'Público')");
        sql("UPDATE ventas.clientes SET nombre = 'Luis' WHERE clientes.id = 2");
        sql("INSERT INTO ventas.pedidos VALUES (10, 1)");
        falla("INSERT INTO ventas.pedidos VALUES (11, 5)");
        falla("DELETE FROM ventas.clientes WHERE ventas.clientes.id = 1");

        filas("SELECT nombre FROM clientes", "Público");
        filas("SELECT public.clientes.nombre FROM public.clientes", "Público");

        // La tabla se puede nombrar con el esquema, sin él o con un alias
        filas("SELECT clientes.nombre, ventas.pedidos.id FROM ventas.clientes JOIN ventas.pedidos "
                + "ON pedidos.cliente = ventas.clientes.id", "Ana\t10");
        filas("SELECT v.nombre, c.nombre FROM ventas.clientes v JOIN compras.clientes c ON c.id = v.id", "Ana\tProveedor");
        filas("SELECT ventas.clientes.nombre, compras.clientes.nombre FROM ventas.clientes JOIN compras.clientes "
                + "ON compras.clientes.id = ventas.clientes.id", "Ana\tProveedor");
        falla("SELECT clientes.nombre FROM ventas.clientes JOIN compras.clientes ON ventas.clientes.id = compras.clientes.id");
        falla("SELECT compras.clientes.nombre FROM ventas.clientes");

        sql("CREATE TRIGGER avisa AFTER INSERT ON compras.clientes BEGIN INSERT INTO n VALUES (NEW.id, 1000); END");
        sql("INSERT INTO compras.clientes VALUES (2, 'Otro')");
        filas("SELECT i FROM n WHERE j = 1000", "2");

        falla("DROP SCHEMA compras");
        sql("DROP TABLE compras.clientes");
        sql("DROP SCHEMA compras");
        falla("DROP SCHEMA compras");
        falla("CREATE TABLE compras.x (id INT)");
        falla("DROP TABLE SYS_ESQUEMAS");
        falla("INSERT INTO SYS_ESQUEMAS VALUES ('X')");
    }

    private static void permisos(Executor executor) {

        sql("CREATE USER ana PASSWORD 'secreto-de-ana'");
        sql("CREATE SCHEMA suyo AUTHORIZATION ana");
        falla("CREATE SCHEMA mal AUTHORIZATION nadie");

        Conexion admin = conexion;
        conexion = executor.abrirSesion("ana", "secreto-de-ana".toCharArray());

        // Solo en su esquema
        sql("CREATE TABLE suyo.t (id INT)");
        sql("DO BEGIN FOR i IN 1..3 DO INSERT INTO suyo.t VALUES (i); END FOR; END");
        filas("SELECT COUNT(*) FROM suyo.t", "3");
        prohibido("CREATE TABLE ventas.t (id INT)");
        prohibido("CREATE TABLE t (id INT)");
        prohibido("SELECT * FROM ventas.clientes");
        prohibido("DO BEGIN DELETE FROM ventas.clientes; END");
        prohibido("CREATE SCHEMA otro");
        prohibido("DROP SCHEMA suyo");
        prohibido("DROP TABLE ventas.pedidos");

        admin.execute("GRANT SELECT ON ventas.clientes TO ana");
        filas("SELECT COUNT(*) FROM ventas.clientes", "2");
        prohibido("DELETE FROM ventas.clientes");

        conexion = admin;
        falla("DROP USER ana");
        sql("DROP TABLE suyo.t");
        sql("DROP SCHEMA suyo");
        sql("DROP USER ana");
    }

    private static String sql(String consulta) {
        return conexion.execute(consulta);
    }

    private static void filas(String consulta, String... esperadas) {
        var actuales = sql(consulta).lines().skip(2).map(String::strip).toList();
        comprobar(actuales.equals(Arrays.asList(esperadas)), consulta + " devolvió " + actuales);
    }

    private static void falla(String consulta) {
        try {
            sql(consulta);
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError("Debió fallar: " + consulta);
    }

    private static void prohibido(String consulta) {
        try {
            sql(consulta);
        } catch (SecurityException e) {
            return;
        }
        throw new AssertionError("Debió prohibirse: " + consulta);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
