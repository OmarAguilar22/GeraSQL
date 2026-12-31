package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

// SERIAL, secuencias, DEFAULT y NOT NULL. Ejecutar main
public class SecuenciasCheck {

    private static Conexion conexion;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");

        try {

            try (Executor executor = SqlCheck.abrir(carpeta.resolve("a.db"))) {
                conexion = executor;
                serial();
                secuencias();
                defectos();
                noNulas();
                permisos(executor);
                Respaldo.exportar(executor, carpeta.resolve("copia.sql"));
            }

            // Al volver a abrir y en una copia importada se sigue por donde iba
            try (Executor executor = SqlCheck.abrir(carpeta.resolve("a.db"))) {
                conexion = executor;
                continua();
            }

            try (Executor executor = SqlCheck.abrir(carpeta.resolve("b.db"))) {
                conexion = executor;
                Respaldo.importar(executor, carpeta.resolve("copia.sql"));
                continua();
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

    private static void serial() {

        sql("CREATE SCHEMA v");
        sql("CREATE TABLE v.t (id SERIAL PRIMARY KEY, s TEXT)");
        sql("INSERT INTO v.t (s) VALUES ('a')");
        sql("DO BEGIN FOR i IN 1..3 DO INSERT INTO v.t (s) VALUES ('b'); END FOR; END");
        filas("SELECT id FROM v.t ORDER BY id", "1", "2", "3", "4");

        // Lo que se deshace no gasta números, y no se repite ninguno
        sql("BEGIN");
        sql("INSERT INTO v.t (s) VALUES ('c')");
        sql("ROLLBACK");
        sql("BEGIN");
        sql("INSERT INTO v.t (s) VALUES ('d')");
        falla("INSERT INTO v.t (id, s) VALUES (1, 'repetido')");
        sql("COMMIT");
        filas("SELECT id FROM v.t WHERE s = 'd'", "5");

        falla("INSERT INTO v.t VALUES (NULL, 'x')");
        falla("CREATE TABLE x (id SERIAL DEFAULT 1)");
        falla("DROP SEQUENCE v.t_id_seq");
        falla("ALTER TABLE v.t ALTER COLUMN id DROP NOT NULL");

        // Se va con su tabla
        sql("CREATE TABLE u (id SERIAL)");
        sql("DROP TABLE u");
        sql("CREATE TABLE u (id SERIAL)");
        sql("DROP TABLE u");
        filas("SELECT nombre FROM SYS_SECUENCIAS", "V.T_ID_SEQ");
    }

    private static void secuencias() {

        sql("CREATE SEQUENCE folio START WITH 1000");
        falla("CREATE SEQUENCE FOLIO");
        filas("SELECT NEXTVAL('folio')", "1000");
        filas("SELECT nextval('FOLIO') + 1", "1002");
        filas("SELECT siguiente FROM SYS_SECUENCIAS WHERE nombre = 'FOLIO'", "1002");

        sql("BEGIN");
        filas("SELECT NEXTVAL('folio')", "1002");
        sql("ROLLBACK");
        filas("SELECT NEXTVAL('folio')", "1002");

        sql("ALTER SEQUENCE folio RESTART WITH 2147483646");
        filas("SELECT NEXTVAL('folio')", "2147483646");
        falla("SELECT NEXTVAL('folio')");
        sql("ALTER SEQUENCE folio RESTART WITH 7");

        falla("SELECT NEXTVAL('nada')");
        falla("SELECT NEXTVAL(1)");
        falla("CREATE SEQUENCE x START 99999999999");
        falla("INSERT INTO SYS_SECUENCIAS VALUES ('X', 1)");
        falla("DROP TABLE SYS_SECUENCIAS");
        sql("CREATE FUNCTION f() RETURNS INT AS BEGIN RETURN NEXTVAL('folio'); END");
        falla("SELECT f()");
        sql("DROP FUNCTION f");

        sql("CREATE SEQUENCE otra");
        filas("SELECT NEXTVAL('otra')", "1");
        sql("DROP SEQUENCE otra");
        falla("DROP SEQUENCE otra");
    }

    private static void defectos() {

        sql("CREATE TABLE d (id UUID DEFAULT GEN_RANDOM_UUID() PRIMARY KEY, n INT, f INT DEFAULT NEXTVAL('folio'), "
                + "t TEXT DEFAULT 'it''s' NOT NULL, c DECIMAL(5,2) DEFAULT -1.5 * 2, b BOOLEAN DEFAULT TRUE, "
                + "j JSON DEFAULT '{}', dia DATE DEFAULT CURRENT_DATE + 1, m TIMESTAMPTZ NOT NULL DEFAULT NOW())");
        sql("INSERT INTO d (n) VALUES (1)");
        sql("INSERT INTO d (n) VALUES (2)");
        sql("INSERT INTO d (n, c, b) VALUES (3, NULL, FALSE)");
        filas("SELECT COUNT(*) FROM d WHERE t = 'it''s' AND dia = CURRENT_DATE + 1 AND m <= NOW() AND f = n + 6", "3");
        filas("SELECT COUNT(*) FROM d WHERE c = -3 AND b = TRUE", "2");
        filas("SELECT COUNT(*) FROM d WHERE c IS NULL AND b = FALSE", "1");
        falla("DROP SEQUENCE folio");

        falla("CREATE TABLE x (a INT DEFAULT 'texto')");
        falla("CREATE TABLE x (a DATE DEFAULT 'texto')");
        falla("CREATE TABLE x (a INT, b INT DEFAULT a)");
        falla("CREATE TABLE x (a INT DEFAULT (SELECT 1))");
        falla("CREATE TABLE x (a INT DEFAULT nada())");
        falla("CREATE TABLE x (a INT DEFAULT)");
        falla("SELECT * FROM x");
    }

    private static void noNulas() {

        sql("CREATE TABLE n (id INT PRIMARY KEY, a TEXT)");
        sql("INSERT INTO n (id) VALUES (1)");
        falla("ALTER TABLE n ALTER COLUMN a SET NOT NULL");
        sql("INSERT INTO n (id) VALUES (2)");
        sql("UPDATE n SET a = 'x'");
        sql("ALTER TABLE n ALTER COLUMN a SET NOT NULL");
        falla("INSERT INTO n (id) VALUES (3)");
        falla("UPDATE n SET a = NULL");
        sql("ALTER TABLE n ALTER a DROP NOT NULL");
        sql("INSERT INTO n (id) VALUES (3)");
        falla("ALTER TABLE n ALTER COLUMN id DROP NOT NULL");
        falla("ALTER TABLE n ALTER COLUMN zz SET NOT NULL");
    }

    private static void permisos(Executor executor) {

        sql("CREATE USER ana PASSWORD 'secreto-de-ana'");
        sql("GRANT INSERT ON v.t TO ana");
        sql("GRANT CREATE TABLE TO ana");

        Conexion admin = conexion;
        conexion = executor.abrirSesion("ana", "secreto-de-ana".toCharArray());

        // Insertar no necesita permiso sobre la secuencia; usarla suelta sí
        sql("INSERT INTO v.t (s) VALUES ('ana')");
        prohibido("SELECT NEXTVAL('v.t_id_seq')");
        prohibido("SELECT NEXTVAL('folio')");
        prohibido("SELECT NEXTVAL('nada')");
        prohibido("ALTER SEQUENCE folio RESTART WITH 1");
        prohibido("DROP SEQUENCE folio");
        prohibido("ALTER TABLE v.t ALTER COLUMN s SET NOT NULL");

        // No sirve para gastar la de otro, ni aunque inserte un administrador
        sql("CREATE TABLE trampa (a INT, b INT DEFAULT NEXTVAL('folio'))");
        prohibido("INSERT INTO trampa (a) VALUES (1)");

        try {
            admin.execute("INSERT INTO trampa (a) VALUES (1)");
            throw new AssertionError("Debió prohibirse");
        } catch (SecurityException e) {
            // Como debe ser
        }

        sql("DROP TABLE trampa");
        sql("CREATE SEQUENCE suya");
        filas("SELECT NEXTVAL('suya')", "1");
        sql("CREATE TABLE ta (id SERIAL, s TEXT)");
        admin.execute("INSERT INTO ta (s) VALUES ('x')");
        filas("SELECT id FROM ta", "1");
        sql("DROP TABLE ta");

        conexion = admin;
        falla("DROP USER ana");
        sql("DROP SEQUENCE suya");
        sql("DROP USER ana");
    }

    private static void continua() {
        sql("INSERT INTO v.t (s) VALUES ('z')");
        filas("SELECT id FROM v.t WHERE s = 'z'", "7");
        filas("SELECT COUNT(*) FROM v.t WHERE id = 6 AND s = 'ana'", "1");
        sql("INSERT INTO d (n) VALUES (4)");
        filas("SELECT COUNT(*) FROM d WHERE n = 4 AND f = 10 AND t = 'it''s' AND id IS NOT NULL AND b = TRUE", "1");
        falla("INSERT INTO d (n, t) VALUES (5, NULL)");
        sql("DROP TABLE v.t");
        filas("SELECT nombre FROM SYS_SECUENCIAS", "FOLIO");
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
