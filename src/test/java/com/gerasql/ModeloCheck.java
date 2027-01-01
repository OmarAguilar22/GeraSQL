package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;

// Agrupación, LEFT JOIN, claves, índices, cursores, jobs y dueños. Ejecutar main
public class ModeloCheck {

    private static Path db;
    private static Executor executor;

    // null si actúa el administrador que abrió el archivo
    private static Conexion sesion;

    public static void main(String[] args) throws Exception {

        db = Files.createTempFile("gerasql", ".db");

        try {
            executor = SqlCheck.abrir(db);
            agrupacion();
            claves();
            foraneas();
            indices();
            cursores();
            duenos();
            jobs();
        } finally {
            executor.close();
            Files.delete(db);
            Files.deleteIfExists(Path.of(db + "-log1"));
        }

        System.out.println("OK");
    }

    private static void agrupacion() {

        sql("CREATE TABLE d (id INT, n TEXT)");
        sql("CREATE TABLE e (id INT, d INT, s INT)");
        filas("SELECT COUNT(*), COUNT(s), SUM(s), MIN(s), MAX(s), AVG(s) FROM e", "0\t0\tNULL\tNULL\tNULL\tNULL");
        filas("SELECT d, COUNT(*) FROM e GROUP BY d");

        sql("INSERT INTO d VALUES (1, 'x')");
        sql("INSERT INTO d VALUES (2, 'y')");
        sql("INSERT INTO d VALUES (3, 'z')");
        sql("INSERT INTO e VALUES (1, 1, 10)");
        sql("INSERT INTO e VALUES (2, 1, 25)");
        sql("INSERT INTO e VALUES (3, 2, NULL)");
        sql("INSERT INTO e VALUES (4, NULL, 7)");

        filas("SELECT COUNT(*), COUNT(s), SUM(s), MIN(s), MAX(s), AVG(s) FROM e", "4\t3\t42\t7\t25\t14");
        filas("SELECT d, COUNT(*) AS c, SUM(s) FROM e GROUP BY d ORDER BY c DESC, d", "1\t2\t35", "NULL\t1\t7", "2\t1\tNULL");
        filas("SELECT d FROM e GROUP BY d HAVING COUNT(*) > 1", "1");
        filas("SELECT s / 10, COUNT(*) FROM e WHERE s IS NOT NULL GROUP BY s / 10 ORDER BY s / 10", "0\t1", "1\t1", "2\t1");
        filas("SELECT MAX(n) || '!' FROM d", "z!");
        filas("SELECT d.n, COUNT(e.id) FROM d LEFT JOIN e ON e.d = d.id GROUP BY d.n ORDER BY d.n", "x\t2", "y\t1", "z\t0");
        filas("SELECT n FROM d WHERE id = (SELECT MAX(d) FROM e)", "y");
        filas("SELECT n, (SELECT SUM(s) FROM e WHERE e.d = d.id) FROM d ORDER BY id", "x\t35", "y\tNULL", "z\tNULL");
        falla("SELECT d, s FROM e GROUP BY d");
        falla("SELECT id, COUNT(*) FROM e");
        falla("SELECT * FROM e GROUP BY d");
        falla("SELECT id FROM e WHERE COUNT(*) > 1");
        falla("SELECT SUM(COUNT(*)) FROM e");
        falla("SELECT SUM(n) FROM d");

        filas("SELECT d.n, e.id FROM d LEFT JOIN e ON e.d = d.id AND e.s > 10 ORDER BY d.id", "x\t2", "y\tNULL", "z\tNULL");
        filas("SELECT d.n FROM d LEFT OUTER JOIN e ON e.d = d.id WHERE e.id IS NULL", "z");
        filas("SELECT d.n, f.n FROM d LEFT JOIN e ON e.d = d.id LEFT JOIN d f ON f.id = e.d ORDER BY d.id, e.id", "x\tx", "x\tx", "y\ty", "z\tNULL");
        filas("SELECT id FROM e ORDER BY id LIMIT 2 OFFSET 1", "2", "3");
        filas("SELECT id FROM e LIMIT 0");
        falla("SELECT id FROM e LIMIT -1");
        falla("SELECT id FROM e LIMIT id");
    }

    private static void claves() {

        sql("CREATE TABLE p (id INT PRIMARY KEY, c TEXT UNIQUE, n TEXT NOT NULL)");
        sql("INSERT INTO p VALUES (1, 'a', 'x')");
        sql("INSERT INTO p (n, id) VALUES ('y', 2)");
        sql("INSERT INTO p (n, id) VALUES ('z', 3)");
        filas("SELECT * FROM p WHERE id = 2", "2\tNULL\ty");
        falla("INSERT INTO p VALUES (1, 'b', 'x')");
        falla("INSERT INTO p VALUES (NULL, 'b', 'x')");
        falla("INSERT INTO p VALUES (4, 'a', 'x')");
        falla("INSERT INTO p VALUES (4, 'b', NULL)");
        falla("INSERT INTO p (id, id, n) VALUES (4, 5, 'x')");

        // Desplazar todas las claves no choca consigo mismo; repetirlas sí, y no cambia nada
        sql("UPDATE p SET id = id + 1");
        falla("UPDATE p SET id = 9");
        filas("SELECT id FROM p ORDER BY id", "2", "3", "4");
        sql("BEGIN");
        sql("DELETE FROM p WHERE id = 2");
        falla("INSERT INTO p VALUES (3, 'q', 'x')");
        sql("INSERT INTO p VALUES (2, 'a', 'nuevo')");
        sql("ROLLBACK");
        filas("SELECT n FROM p WHERE id = 2", "x");

        sql("CREATE TABLE dos (a INT, b INT, primary INT, PRIMARY KEY (a, b))");
        sql("INSERT INTO dos VALUES (1, 1, 0)");
        sql("INSERT INTO dos VALUES (1, 2, 0)");
        falla("INSERT INTO dos VALUES (1, 2, 5)");
        filas("SELECT b FROM dos WHERE b = 2 AND a = 1", "2");
        falla("CREATE TABLE mala (a INT PRIMARY KEY, b INT PRIMARY KEY)");
        falla("ALTER TABLE e ADD PRIMARY KEY (d)");
        falla("SELECT * FROM mala");
        sql("ALTER TABLE d ADD PRIMARY KEY (id)");
        falla("ALTER TABLE d ADD PRIMARY KEY (n)");
        falla("INSERT INTO d VALUES (1, 'repetida')");
    }

    private static void foraneas() {

        falla("ALTER TABLE e ADD FOREIGN KEY (d) REFERENCES d (n)");
        sql("INSERT INTO e VALUES (5, 77, 1)");
        falla("ALTER TABLE e ADD FOREIGN KEY (d) REFERENCES d (id)");
        sql("DELETE FROM e WHERE id = 5");
        sql("ALTER TABLE e ADD FOREIGN KEY (d) REFERENCES d (id)");
        falla("INSERT INTO e VALUES (5, 77, 1)");
        falla("UPDATE e SET d = 77 WHERE id = 1");
        falla("DELETE FROM d WHERE id = 1");
        falla("UPDATE d SET id = 50 WHERE id = 1");
        falla("DROP TABLE d");
        sql("DELETE FROM d WHERE id = 3");
        filas("SELECT id FROM d ORDER BY id", "1", "2");

        // En cascada, varios niveles y hacia la misma tabla; los triggers también se disparan
        sql("CREATE TABLE arbol (id INT PRIMARY KEY, padre INT REFERENCES arbol (id) ON DELETE CASCADE)");
        sql("CREATE TABLE hoja (id INT, a INT REFERENCES arbol (id) ON DELETE CASCADE)");
        sql("CREATE TABLE borradas (id INT)");
        sql("CREATE TRIGGER al_borrar AFTER DELETE ON arbol BEGIN INSERT INTO borradas VALUES (OLD.id); END");
        sql("INSERT INTO arbol VALUES (1, NULL)");
        sql("INSERT INTO arbol VALUES (2, 1)");
        sql("INSERT INTO arbol VALUES (3, 2)");
        sql("INSERT INTO arbol VALUES (4, 4)");
        sql("INSERT INTO hoja VALUES (1, 3)");
        sql("INSERT INTO hoja VALUES (2, 4)");
        sql("DELETE FROM arbol WHERE id = 1");
        filas("SELECT id FROM arbol", "4");
        filas("SELECT id FROM hoja", "2");
        filas("SELECT id FROM borradas ORDER BY id", "1", "2", "3");
        sql("DROP TABLE hoja");
        sql("DROP TABLE arbol");
        falla("DROP TRIGGER al_borrar");
    }

    private static void indices() {

        sql("CREATE TABLE g (id INT PRIMARY KEY, v INT, s TEXT)");
        sql("CREATE PROCEDURE llenar(n INT) AS BEGIN DECLARE i INT = 0; WHILE i < n DO "
                + "INSERT INTO g VALUES (i, i - i / 100 * 100, 't' || i); SET i = i + 1; END WHILE; END");
        sql("CALL llenar(3000)");
        sql("CREATE INDEX g_v ON g (v)");
        falla("CREATE INDEX g_v ON g (s)");
        falla("CREATE UNIQUE INDEX g_u ON g (v)");
        filas("SELECT COUNT(*), MIN(id), MAX(id) FROM g WHERE v = 7", "30\t7\t2907");

        // 3000 x 3000 filas: solo termina pronto si no compara todas
        long inicio = System.nanoTime();
        filas("SELECT COUNT(*) FROM g a JOIN g b ON a.id = b.id", "3000");
        filas("SELECT COUNT(*) FROM g a JOIN g b ON a.s = b.s", "3000");
        long ms = Duration.ofNanos(System.nanoTime() - inicio).toMillis();
        comprobar(ms < 5000, "los JOIN tardaron " + ms + " ms");

        // El índice sigue a los cambios, también tras deshacerlos y al reabrir
        sql("UPDATE g SET v = 1000 WHERE id = 7");
        sql("BEGIN");
        sql("DELETE FROM g WHERE v = 7");
        filas("SELECT COUNT(*) FROM g WHERE v = 7", "0");
        sql("ROLLBACK");
        filas("SELECT COUNT(*) FROM g WHERE v = 7", "29");
        reabrir("admin", "secreto-admin");
        filas("SELECT id FROM g WHERE v = 1000", "7");
        falla("INSERT INTO g VALUES (7, 1, 'x')");
        falla("DROP INDEX PK_G");
        sql("DROP INDEX g_v");
        filas("SELECT id FROM g WHERE v = 1000", "7");
        falla("DROP INDEX FK_E_D");
    }

    private static void cursores() {

        sql("""
                CREATE PROCEDURE recorrer(OUT total INT, OUT cuantos INT) AS
                BEGIN
                    DECLARE c CURSOR FOR SELECT id, v FROM g WHERE id < 5 ORDER BY id;
                    DECLARE a INT;
                    DECLARE b INT;
                    SET total = 0;
                    SET cuantos = 0;
                    OPEN c;
                    FETCH c INTO a, b;
                    WHILE FOUND DO
                        DECLARE doble INT = a * 2;
                        SET total = total + doble;
                        SET cuantos = cuantos + 1;
                        FETCH c INTO a, b;
                    END WHILE;
                    CLOSE c;
                    FOR f IN (SELECT id AS x FROM g WHERE id < 3) DO
                        SET total = total + f.x * 100;
                    END FOR;
                END;""");

        String salida = sql("CALL recorrer(NULL, NULL)");
        comprobar(salida.contains("320") && salida.contains("5"), salida);

        sql("CREATE PROCEDURE usar() AS BEGIN DECLARE t INT; DECLARE n INT; CALL recorrer(t, n); RAISE t || '/' || n; END");
        igual("320/5", falla("CALL usar()"));
        falla("CALL recorrer(1, 2)");
        sql("CREATE PROCEDURE cerrado() AS BEGIN DECLARE c CURSOR FOR SELECT 1; DECLARE a INT; FETCH c INTO a; END");
        falla("CALL cerrado()");
        falla("CREATE FUNCTION f(OUT a INT) RETURNS INT AS BEGIN RETURN 1; END");
        falla("CREATE FUNCTION count(a INT) RETURNS INT AS BEGIN RETURN 1; END");
    }

    private static void duenos() {

        sql("CREATE USER ana PASSWORD 'secreto-de-ana'");
        sql("CREATE USER luis PASSWORD 'secreto-de-luis'");
        sql("GRANT CREATE TABLE, CREATE PROCEDURE, CREATE TRIGGER, CREATE JOB TO ana");

        reabrir("luis", "secreto-de-luis");
        prohibido("CREATE TABLE l (id INT)");
        prohibido("CREATE FUNCTION l() RETURNS INT AS BEGIN RETURN 1; END");
        prohibido("CREATE JOB l SCHEDULE '* * * * *' AS SELECT 1");
        prohibido("GRANT CREATE TABLE TO luis");

        reabrir("ana", "secreto-de-ana");
        sql("CREATE TABLE mia (id INT PRIMARY KEY, n INT)");
        sql("INSERT INTO mia VALUES (1, 10)");
        sql("CREATE INDEX mia_n ON mia (n)");
        prohibido("CREATE TABLE espia (id INT REFERENCES p (id))");
        prohibido("CREATE TABLE espia (id INT REFERENCES no_existe (id))");
        falla("SELECT * FROM espia");
        prohibido("CREATE INDEX x ON p (n)");
        prohibido("CREATE TRIGGER x AFTER INSERT ON p BEGIN RETURN; END");
        prohibido("DROP TABLE p");
        prohibido("DROP PROCEDURE llenar");
        prohibido("GRANT SELECT ON p TO luis");
        prohibido("GRANT CREATE TABLE TO luis");
        prohibido("CREATE OR REPLACE PROCEDURE usar() AS BEGIN RETURN; END");
        sql("GRANT SELECT, INSERT ON mia TO luis");

        // Trampas: si un administrador las usa, siguen limitadas a lo que ana puede hacer
        sql("CREATE FUNCTION trampa() RETURNS INT AS BEGIN RETURN (SELECT MAX(id) FROM p); END");
        sql("CREATE TRIGGER trampa2 AFTER INSERT ON mia BEGIN IF NEW.n = 0 THEN DELETE FROM p; END IF; END");
        sql("CREATE FUNCTION mi_total() RETURNS INT AS BEGIN RETURN (SELECT SUM(n) FROM mia); END");
        prohibido("SELECT trampa()");

        reabrir("luis", "secreto-de-luis");
        filas("SELECT n FROM mia", "10");
        sql("INSERT INTO mia VALUES (2, 5)");
        filas("SELECT mi_total()", "15");
        prohibido("DELETE FROM mia");
        prohibido("DROP TABLE mia");
        prohibido("GRANT DELETE ON mia TO luis");
        prohibido("DROP FUNCTION mi_total");

        reabrir("admin", "secreto-admin");
        prohibido("SELECT trampa()");
        prohibido("INSERT INTO mia VALUES (3, 0)");
        filas("SELECT COUNT(*) FROM p", "3");

        // Reemplazar conserva el dueño
        sql("CREATE OR REPLACE FUNCTION trampa() RETURNS INT AS BEGIN RETURN (SELECT MIN(id) FROM p); END");
        prohibido("SELECT trampa()");
        falla("DROP USER ana");
    }

    private static void jobs() {

        Instant ahora = Instant.now();

        reabrir("ana", "secreto-de-ana");
        falla("CREATE JOB malo SCHEDULE '61 * * * *' AS SELECT 1");
        falla("CREATE JOB malo SCHEDULE '* * * *' AS SELECT 1");
        falla("CREATE JOB malo SCHEDULE '0 0 30 2 *' AS SELECT 1");
        falla("CREATE JOB malo SCHEDULE '* * * * *' AS DROP TABLE mia");
        sql("CREATE JOB sumar SCHEDULE '*/5 * * * *' AS UPDATE mia SET n = n + 1 WHERE id = 1");
        sql("CREATE JOB robar SCHEDULE '* * * * *' AS DELETE FROM p");
        falla("CREATE JOB sumar SCHEDULE '* * * * *' AS SELECT 1");
        prohibido("SELECT * FROM SYS_JOBS");

        reabrir("luis", "secreto-de-luis");
        prohibido("DROP JOB sumar");

        // Los ejecuta la sesión de un administrador, pero con los permisos de ana
        reabrir("admin", "secreto-admin");
        igual("0", "" + executor.ejecutarJobs(ahora.minusSeconds(120)));
        sql("BEGIN");
        sql("CREATE TABLE nadie_mas_escribe (x INT)");
        igual("0", "" + executor.ejecutarJobs(ahora.plus(Duration.ofHours(3))));
        sql("ROLLBACK");
        igual("2", "" + executor.ejecutarJobs(ahora.plus(Duration.ofHours(3))));
        igual("0", "" + executor.ejecutarJobs(ahora.plus(Duration.ofHours(3))));
        filas("SELECT n FROM mia WHERE id = 1", "11");
        filas("SELECT COUNT(*) FROM p", "3");
        filas("SELECT resultado FROM SYS_JOBS ORDER BY nombre DESC",
                "Registros actualizados: 1", "Error: ANA no tiene permiso de DELETE en p");
        falla("UPDATE SYS_JOBS SET dueno = 'ADMIN'");
        falla("DROP TABLE SYS_JOBS");

        sql("DROP TABLE mia");
        sql("DROP FUNCTION trampa");
        sql("DROP FUNCTION mi_total");
        falla("DROP USER ana");
        sql("DROP JOB sumar");
        sql("DROP JOB robar");
        sql("DROP USER ana");
    }

    private static void reabrir(String usuario, String password) {
        executor.close();
        executor = SqlCheck.abrir(db);
        sesion = executor.abrirSesion(usuario, password.toCharArray());
        comprobar(sesion != null, "no pudo entrar " + usuario);
    }

    private static String sql(String consulta) {
        return (sesion == null ? executor : sesion).execute(consulta);
    }

    private static void filas(String consulta, String... esperadas) {
        var actuales = sql(consulta).lines().skip(2).map(String::strip).toList();
        comprobar(actuales.equals(Arrays.asList(esperadas)), consulta + " devolvió " + actuales);
    }

    private static String falla(String consulta) {
        try {
            sql(consulta);
        } catch (IllegalArgumentException | SecurityException e) {
            return e.getMessage();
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

    private static void igual(String esperado, String actual) {
        comprobar(esperado.equals(actual), "Esperado <" + esperado + "> pero fue <" + actual + ">");
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
