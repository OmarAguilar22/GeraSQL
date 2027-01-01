package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

// SERIAL, secuencias, DEFAULT, NOT NULL, VARCHAR INSERT ... SELECT y UPDATE con SELECT. Ejecutar main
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
                varchar();
                insertarSelect();
                variasFilas();
                actualizarSelect();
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

        // Como en PostgreSQL, lo que se deshace deja un hueco: si no, las transacciones tendrían que esperarse
        sql("BEGIN");
        sql("INSERT INTO v.t (s) VALUES ('c')");
        sql("ROLLBACK");
        sql("BEGIN");
        sql("INSERT INTO v.t (s) VALUES ('d')");
        falla("INSERT INTO v.t (id, s) VALUES (1, 'repetido')");
        sql("COMMIT");
        filas("SELECT id FROM v.t WHERE s = 'd'", "6");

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
        filas("SELECT NEXTVAL('folio')", "1003");

        sql("ALTER SEQUENCE folio RESTART WITH 2147483646");
        filas("SELECT NEXTVAL('folio'), NEXTVAL('folio'), NEXTVAL('folio')", "2147483646\t2147483647\t2147483648");
        sql("ALTER SEQUENCE folio RESTART WITH 9223372036854775806");
        filas("SELECT NEXTVAL('folio')", "9223372036854775806");
        falla("SELECT NEXTVAL('folio')");
        sql("ALTER SEQUENCE folio RESTART WITH 7");

        falla("SELECT NEXTVAL('nada')");
        falla("SELECT NEXTVAL(1)");
        falla("CREATE SEQUENCE x START 99999999999999999999");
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

    private static void varchar() {

        sql("CREATE TABLE c (id SERIAL, s VARCHAR(5) DEFAULT 'abc', libre VARCHAR, PRIMARY KEY (id))");
        sql("CREATE INDEX c_s ON c (s)");
        sql("INSERT INTO c (s) VALUES ('ñandú')");
        sql("INSERT INTO c (s) VALUES ('😀😀😀😀😀')");
        sql("INSERT INTO c (libre) VALUES ('" + "x".repeat(500) + "')");
        falla("INSERT INTO c (s) VALUES ('123456')");
        falla("INSERT INTO c (s) VALUES (5)");
        falla("UPDATE c SET s = s || '6' WHERE id = 1");
        falla("SELECT CAST('123456' AS VARCHAR(5))");
        filas("SELECT UPPER(CAST(12345 AS VARCHAR(5)) || 'a')", "12345A");
        filas("SELECT id FROM c WHERE s = 'ñandú' OR s = 'abc' ORDER BY id", "1", "3");
        filas("SELECT COUNT(*) FROM c JOIN d ON c.s = d.t", "0");
        falla("CREATE TABLE x (s VARCHAR(0))");
        falla("CREATE TABLE x (s VARCHAR())");
        falla("CREATE TABLE x (s VARCHAR(2) DEFAULT 'abc')");
        falla("DECLARE v VARCHAR(2) = 'abc'; BEGIN SELECT v; END");
        sql("CREATE TRIGGER largo BEFORE INSERT ON c BEGIN SET NEW.s = NEW.s || '-'; END");
        falla("INSERT INTO c (s) VALUES ('12345')");
        sql("DROP TRIGGER largo");
    }

    private static void insertarSelect() {

        sql("CREATE TABLE o (id INT, padre INT, s TEXT)");
        sql("INSERT INTO o VALUES (2, 1, 'hijo')");
        sql("INSERT INTO o VALUES (1, NULL, 'padre')");

        // Las claves foráneas se comprueban al final: aquí el hijo va antes
        sql("CREATE TABLE p (id INT PRIMARY KEY, padre INT REFERENCES p(id), s VARCHAR(5))");
        comprobar(sql("INSERT INTO p SELECT * FROM o").equals("Registros insertados: 2"), "mensaje");
        filas("SELECT s FROM p ORDER BY id", "padre", "hijo");

        // Todo o nada
        falla("INSERT INTO p SELECT id + 2, padre, s || '12' FROM o");
        falla("INSERT INTO p SELECT id + 1, padre, s FROM o");
        falla("INSERT INTO p SELECT id + 10, 99, s FROM o");
        falla("INSERT INTO p SELECT id FROM o");
        falla("INSERT INTO p (id, s) SELECT id FROM o");
        filas("SELECT COUNT(*) FROM p", "2");

        // En la misma tabla, con paréntesis, agrupado, sin filas y dentro de un bloque
        sql("INSERT INTO o (SELECT id + 10, padre, s FROM o)");
        filas("SELECT COUNT(*) FROM o", "4");
        sql("CREATE TABLE r (id SERIAL PRIMARY KEY, s TEXT, n INT)");
        sql("INSERT INTO r (s, n) SELECT s, COUNT(*) FROM o GROUP BY s ORDER BY s");
        filas("SELECT s FROM r WHERE n = 2 ORDER BY id", "hijo", "padre");
        sql("INSERT INTO r (SELECT NEXTVAL('r_id_seq'), 'omar', 0)");
        filas("SELECT id FROM r WHERE s = 'omar'", "3");
        comprobar(sql("INSERT INTO r (s) (SELECT s FROM o WHERE id = 99)").equals("Registros insertados: 0"), "sin filas");
        sql("DECLARE v INT = 10; BEGIN INSERT INTO r (s, n) SELECT s, v FROM o WHERE id > v; END");
        filas("SELECT COUNT(*) FROM r WHERE n = 10", "2");
        falla("INSERT INTO r (s) (SELECT s FROM o");

        // Cada fila dispara el trigger
        sql("CREATE TRIGGER tr AFTER INSERT ON o BEGIN INSERT INTO r (s, n) VALUES (NEW.s, 77); END");
        sql("INSERT INTO o SELECT id + 100, NULL, 'z' FROM o");
        filas("SELECT COUNT(*) FROM r WHERE n = 77", "4");
        sql("DROP TRIGGER tr");
    }

    private static void variasFilas() {

        sql("CREATE TABLE vf (id SERIAL PRIMARY KEY, s VARCHAR(5), padre INT REFERENCES vf(id))");
        comprobar(sql("INSERT INTO vf (s) VALUES ('a'), ('b'), (UPPER('c'))").equals("Registros insertados: 3"), "mensaje");
        comprobar(sql("INSERT INTO vf (s) VALUES ('d')").equals("Registro insertado en: vf"), "mensaje de una");
        filas("SELECT s FROM vf ORDER BY id", "a", "b", "C", "d");

        // La primera fila puede depender de la segunda
        sql("INSERT INTO vf VALUES (11, 'e', 12), (12, (SELECT MIN(s) FROM vf WHERE id = 1), NULL)");
        filas("SELECT s FROM vf WHERE id > 10 ORDER BY id", "e", "a");

        // Todo o nada
        falla("INSERT INTO vf (id, s) VALUES (20, 'x'), (1, 'y')");
        falla("INSERT INTO vf (id, s) VALUES (20, 'x'), (20, 'y')");
        falla("INSERT INTO vf (id, s) VALUES (20, 'x'), (21, 'largo!')");
        falla("INSERT INTO vf (id, s) VALUES (20, 'x'), (21)");
        falla("INSERT INTO vf VALUES (20, 'x', NULL), (21, 'y')");
        falla("INSERT INTO vf (id, s) VALUES (20, 'x'), (21, 'y', 1)");
        falla("INSERT INTO vf (id, s) VALUES (20, 'x'),");
        falla("INSERT INTO vf (id, s) VALUES (20, 'x') (21, 'y')");
        filas("SELECT COUNT(*) FROM vf", "6");
        sql("DROP TABLE vf");
    }

    private static void actualizarSelect() {

        sql("CREATE TABLE cli (id INT PRIMARY KEY, total INT, s VARCHAR(5))");
        sql("CREATE TABLE ped (id SERIAL PRIMARY KEY, cli INT, n INT, s TEXT)");
        sql("DO BEGIN FOR i IN 1..3 DO INSERT INTO cli (id) VALUES (i); END FOR; END");
        sql("INSERT INTO ped (cli, n, s) SELECT 1, id * 10, 'uno' FROM cli");
        sql("INSERT INTO ped (cli, n, s) VALUES (2, 5, 'demasiado largo')");

        // Un valor para todas, uno distinto para cada fila, y NULL si no hay
        sql("UPDATE cli SET total = (SELECT MAX(n) FROM ped)");
        filas("SELECT COUNT(*) FROM cli WHERE total = 30", "3");
        sql("UPDATE cli SET total = (SELECT SUM(n) FROM ped WHERE ped.cli = cli.id) + 1");
        filas("SELECT total FROM cli ORDER BY id", "61", "6", "NULL");

        // En el WHERE, y leyendo la misma tabla que cambia
        sql("UPDATE cli SET total = 0 WHERE id NOT IN (SELECT cli FROM ped)");
        sql("UPDATE cli SET total = total + (SELECT SUM(total) FROM cli) WHERE EXISTS (SELECT 1 FROM ped p WHERE p.cli = cli.id)");
        filas("SELECT total FROM cli ORDER BY id", "128", "73", "0");

        // Más de una fila, o un texto que no cabe: no cambia nada
        falla("UPDATE cli SET total = (SELECT n FROM ped)");
        falla("UPDATE cli SET total = (SELECT n, id FROM ped WHERE id = 1)");
        falla("UPDATE cli SET s = (SELECT MAX(s) FROM ped WHERE ped.cli = cli.id), total = 1 WHERE id = 2 OR id = 1 AND 1 = 0");
        falla("UPDATE cli SET s = (SELECT MIN(s) FROM ped)");
        filas("SELECT total FROM cli ORDER BY id", "128", "73", "0");
        sql("UPDATE cli SET s = (SELECT s FROM ped WHERE ped.cli = cli.id LIMIT 1) WHERE id = 1");
        filas("SELECT s FROM cli WHERE id = 1", "uno");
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
        prohibido("INSERT INTO v.t (s) SELECT s FROM o");
        prohibido("INSERT INTO v.t (s) SELECT s FROM v.t");
        prohibido("INSERT INTO o SELECT 1, 1, 'x'");
        admin.execute("GRANT SELECT, UPDATE ON cli TO ana");
        prohibido("UPDATE cli SET total = (SELECT MAX(n) FROM ped)");
        prohibido("UPDATE cli SET total = 1 WHERE id IN (SELECT cli FROM ped)");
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
        filas("SELECT id FROM v.t WHERE s = 'z'", "8");
        filas("SELECT COUNT(*) FROM v.t WHERE id = 7 AND s = 'ana'", "1");
        sql("INSERT INTO d (n) VALUES (4)");
        filas("SELECT COUNT(*) FROM d WHERE n = 4 AND f = 10 AND t = 'it''s' AND id IS NOT NULL AND b = TRUE", "1");
        falla("INSERT INTO d (n, t) VALUES (5, NULL)");
        falla("INSERT INTO c (s) VALUES ('123456')");
        filas("SELECT s FROM c WHERE id = 1", "ñandú");
        sql("DROP TABLE v.t");
        filas("SELECT nombre FROM SYS_SECUENCIAS ORDER BY nombre", "C_ID_SEQ", "FOLIO", "PED_ID_SEQ", "R_ID_SEQ");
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
