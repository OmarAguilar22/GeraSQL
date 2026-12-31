package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

// JOIN, subconsultas, funciones, procedimientos, paquetes y triggers. Ejecutar main
public class ProgramasCheck {

    private static Path db;
    private static Executor executor;

    // null si actúa el administrador que abrió el archivo
    private static Conexion sesion;

    public static void main(String[] args) throws Exception {

        db = Files.createTempFile("gerasql", ".db");

        try {
            executor = SqlCheck.abrir(db);
            datos();
            joins();
            subconsultas();
            expresiones();
            funciones();
            procedimientos();
            paquetes();
            triggers();
            transacciones();
            permisos();
        } finally {
            executor.close();
            Files.delete(db);
            Files.deleteIfExists(Path.of(db + "-log1"));
        }

        System.out.println("OK");
    }

    private static void datos() {
        sql("CREATE TABLE cli (id INT, nombre TEXT, jefe INT)");
        sql("INSERT INTO cli VALUES (1, 'Ana', NULL)");
        sql("INSERT INTO cli VALUES (2, 'Omar', 1)");
        sql("INSERT INTO cli VALUES (3, 'Eva', 1)");
        sql("CREATE TABLE ped (id INT, cli INT, total INT)");
        sql("INSERT INTO ped VALUES (10, 1, 100)");
        sql("INSERT INTO ped VALUES (11, 1, 50)");
        sql("INSERT INTO ped VALUES (12, 2, 70)");
        sql("INSERT INTO ped VALUES (13, NULL, 5)");
    }

    private static void joins() {
        filas("SELECT c.nombre, p.total FROM cli c INNER JOIN ped p ON c.id = p.cli ORDER BY p.id", "Ana\t100", "Ana\t50", "Omar\t70");
        filas("SELECT nombre, total FROM cli JOIN ped ON cli.id = ped.cli WHERE total > 60 ORDER BY total", "Omar\t70", "Ana\t100");
        filas("SELECT a.nombre, b.nombre AS jefe FROM cli AS a JOIN cli AS b ON a.jefe = b.id ORDER BY a.id", "Omar\tAna", "Eva\tAna");
        filas("SELECT * FROM cli c JOIN ped p ON c.id = p.cli AND p.total = 70", "2\tOmar\t1\t12\t2\t70");
        filas("SELECT e.nombre, p.id FROM cli e JOIN cli j ON e.jefe = j.id JOIN ped p ON p.cli = j.id ORDER BY e.id, p.id DESC",
                "Omar\t11", "Omar\t10", "Eva\t11", "Eva\t10");
        falla("SELECT id FROM cli JOIN ped ON cli.id = ped.cli");
        falla("SELECT * FROM cli JOIN cli ON 1 = 1");
        falla("SELECT * FROM cli CROSS JOIN ped ON cli.id = ped.cli");
        falla("SELECT * FROM cli JOIN ped");
        falla("SELECT cli.nombre FROM cli c");
        falla("SELECT * FROM cli c JOIN ped p ON p.cli = x.id JOIN cli x ON x.id = c.id");
        falla("SELECT * FROM cli c JOIN ped p ON c.nombre = p.id");
    }

    private static void subconsultas() {
        filas("SELECT nombre FROM cli WHERE id IN (SELECT cli FROM ped) ORDER BY id", "Ana", "Omar");
        filas("SELECT nombre FROM cli WHERE id IN (2, 3) ORDER BY id", "Omar", "Eva");
        // Con un NULL en la lista, NOT IN nunca es verdadero
        filas("SELECT nombre FROM cli WHERE id NOT IN (SELECT cli FROM ped)");
        filas("SELECT nombre FROM cli WHERE id NOT IN (SELECT cli FROM ped WHERE cli IS NOT NULL)", "Eva");
        filas("SELECT nombre FROM cli c WHERE NOT EXISTS (SELECT id FROM ped p WHERE p.cli = c.id)", "Eva");
        filas("SELECT nombre, (SELECT total FROM ped WHERE cli = cli.id AND total > 60) AS t FROM cli ORDER BY id", "Ana\t100", "Omar\t70", "Eva\tNULL");
        filas("SELECT nombre, (SELECT p.total FROM ped p WHERE p.cli = c.id AND p.total > 60) AS t FROM cli c ORDER BY t DESC", "Ana\t100", "Omar\t70", "Eva\tNULL");
        // Dos niveles: la de dentro usa la fila de la consulta principal
        filas("SELECT nombre FROM cli c WHERE EXISTS (SELECT id FROM ped p WHERE p.id IN (SELECT id FROM ped q WHERE q.cli = c.id AND q.total = 70))", "Omar");
        falla("SELECT (SELECT total FROM ped) FROM cli");
        falla("SELECT nombre FROM cli WHERE id IN (SELECT id, cli FROM ped)");
        falla("SELECT nombre FROM cli WHERE nombre IN (SELECT id FROM ped)");
        filas("SELECT 1 WHERE EXISTS (SELECT id FROM ped WHERE total = 5)", "1");
        igual("Registros actualizados: 2", sql("UPDATE ped SET total = total + 1 WHERE cli IN (SELECT id FROM cli WHERE nombre = 'Ana')"));
        filas("SELECT total FROM ped ORDER BY id", "101", "51", "70", "5");
        sql("UPDATE ped SET total = total - 1 WHERE cli = 1");
    }

    private static void expresiones() {
        filas("SELECT 2 + 3 * 4 - -1, (2 + 3) * 4, 7 / 2, 5-3, - (3), 'a' || 1 || 'b'", "15\t20\t3\t2\t-3\ta1b");
        filas("SELECT NULL + 1, NULL || 'a'", "NULL\tNULL");
        filas("SELECT id FROM cli WHERE NOT jefe = 1");
        filas("SELECT id FROM cli WHERE NOT (jefe = 1 AND id = 2) ORDER BY id", "1", "3");
        filas("SELECT id FROM cli WHERE NOT (jefe = 1 OR id = 1)");
        filas("SELECT id FROM cli WHERE jefe = 1 OR id = 1 ORDER BY 0 - id", "3", "2", "1");
        falla("SELECT 1 / 0");
        falla("SELECT 2147483647 + 1");
        falla("SELECT 'a' + 1");
        falla("SELECT id FROM cli WHERE id");
        falla("SELECT id FROM cli ORDER BY 1");
        falla("INSERT INTO cli VALUES (1 = 1, 'x', 1)");
        // Las palabras nuevas siguen sirviendo como nombres
        sql("CREATE TABLE nombres (number INT, string TEXT, join INT, call INT, exists INT)");
        sql("INSERT INTO nombres VALUES (1, 's', 2, 3, 4)");
        filas("SELECT number, string, call, exists FROM nombres WHERE number = 1 AND string = 's'", "1\ts\t3\t4");
    }

    private static void funciones() {

        sql("CREATE FUNCTION doble(x INT) RETURNS INT AS BEGIN RETURN x * 2; END;");
        filas("SELECT doble(id) FROM cli WHERE doble(id) > 2 ORDER BY id", "4", "6");

        sql("""
                CREATE FUNCTION factorial(n INT) RETURNS INT AS
                BEGIN
                    IF n < 0 THEN RAISE 'negativo: ' || n;
                    ELSEIF n <= 1 THEN RETURN 1;
                    ELSE RETURN n * factorial(n - 1);
                    END IF;
                END;""");
        filas("SELECT factorial(10)", "3628800");
        igual("negativo: -1", falla("SELECT factorial(-1)"));
        falla("SELECT factorial(50)");

        sql("""
                CREATE FUNCTION suma(cliente INT) RETURNS INT AS
                BEGIN
                    DECLARE acumulado INT = 0;
                    DECLARE actual INT = 0;
                    WHILE EXISTS (SELECT id FROM ped WHERE cli = cliente AND id > actual) DO
                        SET actual = (SELECT id FROM ped p WHERE p.cli = cliente AND p.id > actual
                            AND NOT EXISTS (SELECT id FROM ped q WHERE q.cli = cliente AND q.id > actual AND q.id < p.id));
                        SET acumulado = acumulado + (SELECT total FROM ped WHERE id = actual);
                    END WHILE;
                    RETURN acumulado;
                END;""");
        filas("SELECT nombre, suma(id) FROM cli ORDER BY id", "Ana\t150", "Omar\t70", "Eva\t0");

        sql("CREATE FUNCTION infinita(x INT) RETURNS INT AS BEGIN RETURN infinita(x); END");
        falla("SELECT infinita(1)");
        sql("DROP FUNCTION infinita");
        falla("SELECT infinita(1)");

        sql("CREATE FUNCTION mala(x INT) RETURNS INT AS BEGIN DELETE FROM ped; RETURN 1; END");
        falla("SELECT mala(1)");
        sql("CREATE OR REPLACE FUNCTION mala(x INT) RETURNS INT AS BEGIN RETURN 'texto'; END");
        falla("SELECT mala(1)");
        sql("CREATE OR REPLACE FUNCTION mala(x INT) RETURNS INT AS BEGIN SET x = 1; END");
        falla("SELECT mala(1)");
        falla("SELECT doble('a')");
        falla("SELECT doble(1, 2)");
        falla("CREATE FUNCTION doble(x INT) RETURNS INT AS BEGIN RETURN x; END");
        falla("CREATE FUNCTION f(x INT) RETURNS INT AS BEGIN RETURN x END");
        falla("DROP PROCEDURE doble");
        falla("CALL doble(1)");
    }

    private static void procedimientos() {

        sql("""
                CREATE PROCEDURE pedir(nuevo INT, cliente INT, importe INT) AS
                BEGIN
                    IF NOT EXISTS (SELECT id FROM cli WHERE id = cliente) THEN
                        RAISE 'No existe el cliente ' || cliente;
                    END IF;
                    INSERT INTO ped VALUES (nuevo, cliente, importe);
                    IF importe > 1000 THEN RAISE 'Importe excesivo'; END IF;
                    SELECT total FROM ped WHERE id = nuevo;
                END;""");

        String salida = sql("CALL pedir(20, 3, 500)");
        comprobar(salida.contains("500") && salida.endsWith("Procedimiento ejecutado: pedir"), salida);
        igual("No existe el cliente 9", falla("CALL pedir(21, 9, 1)"));

        // Falla después del INSERT: se deshace todo
        falla("CALL pedir(22, 3, 5000)");
        filas("SELECT id FROM ped WHERE id > 19", "20");
        falla("SELECT pedir(1, 1, 1)");
        sql("DELETE FROM ped WHERE id = 20");
    }

    private static void paquetes() {

        sql("""
                CREATE PACKAGE ventas AS
                    FUNCTION iva(x INT) RETURNS INT AS BEGIN RETURN x * 16 / 100; END;
                    FUNCTION final(x INT) RETURNS INT AS BEGIN RETURN x + iva(x); END;
                    PROCEDURE subir(cliente INT) AS
                    BEGIN UPDATE ped SET total = final(total) WHERE cli = cliente; END;
                END;""");

        filas("SELECT ventas.final(100)", "116");
        falla("SELECT iva(100)");
        sql("CALL ventas.subir(1)");
        filas("SELECT total FROM ped WHERE cli = 1 ORDER BY id", "116", "58");
        sql("UPDATE ped SET total = 100 WHERE id = 10");
        sql("UPDATE ped SET total = 50 WHERE id = 11");
        falla("CREATE PACKAGE p AS FUNCTION a() RETURNS INT AS BEGIN RETURN 1; END; FUNCTION A() RETURNS INT AS BEGIN RETURN 2; END; END");
        falla("SELECT p.a()");
        falla("CREATE FUNCTION ventas() RETURNS INT AS BEGIN RETURN 1; END");
    }

    private static void triggers() {

        sql("CREATE TABLE bitacora (que TEXT)");
        sql("""
                CREATE TRIGGER revisar BEFORE INSERT ON ped
                BEGIN
                    IF NEW.total < 0 THEN RAISE 'Total negativo'; END IF;
                    IF NEW.total IS NULL THEN SET NEW.total = 1; END IF;
                END;""");
        sql("CREATE TRIGGER t_ins AFTER INSERT ON ped BEGIN INSERT INTO bitacora VALUES ('alta ' || NEW.id || ' ' || NEW.total); END");
        sql("CREATE TRIGGER t_upd AFTER UPDATE ON ped BEGIN INSERT INTO bitacora VALUES (OLD.total || '->' || NEW.total); END");
        sql("CREATE TRIGGER t_del BEFORE DELETE ON ped BEGIN INSERT INTO bitacora VALUES ('baja ' || OLD.id); END");

        sql("INSERT INTO ped VALUES (30, 1, NULL)");
        igual("Total negativo", falla("INSERT INTO ped VALUES (31, 1, -1)"));
        sql("UPDATE ped SET total = total + 5 WHERE id = 30");
        sql("DELETE FROM ped WHERE id = 30");
        filas("SELECT que FROM bitacora", "alta 30 1", "1->6", "baja 30");

        // Un UPDATE de varias filas dispara una vez por fila
        sql("DELETE FROM bitacora");
        sql("UPDATE ped SET total = total");
        igual("4", "" + sql("SELECT * FROM bitacora").lines().skip(2).count());

        // No puede modificar su propia tabla, ni siquiera a través de otra
        sql("CREATE TRIGGER ciclo AFTER INSERT ON bitacora BEGIN DELETE FROM ped; END");
        falla("INSERT INTO ped VALUES (32, 1, 1)");
        filas("SELECT id FROM ped WHERE id = 32");
        sql("DROP TRIGGER ciclo");

        falla("CREATE TRIGGER x AFTER INSERT ON nada BEGIN RETURN; END");
        falla("CREATE TRIGGER x AFTER SELECT ON ped BEGIN RETURN; END");
        sql("CREATE TRIGGER x AFTER INSERT ON cli BEGIN SET NEW.id = 1; END");
        falla("INSERT INTO cli VALUES (9, 'x', 1)");
        sql("DROP TRIGGER x");
        sql("DELETE FROM bitacora");
    }

    private static void transacciones() {

        // Un fallo a mitad de un programa deshace solo esa instrucción
        sql("BEGIN");
        sql("INSERT INTO ped VALUES (40, 1, 1)");
        sql("CREATE FUNCTION temporal() RETURNS INT AS BEGIN RETURN 1; END");
        falla("CALL pedir(41, 3, 5000)");
        falla("INSERT INTO ped VALUES (42, 1, -1)");
        filas("SELECT id, temporal() FROM ped WHERE id >= 40", "40\t1");
        filas("SELECT que FROM bitacora", "alta 40 1");

        // También si la instrucción fallida había añadido páginas
        sql("CREATE PROCEDURE llenar(n INT) AS BEGIN WHILE n > 0 DO INSERT INTO bitacora VALUES ('"
                + "z".repeat(900) + "'); SET n = n - 1; END WHILE; RAISE 'fin'; END");
        falla("CALL llenar(40)");
        filas("SELECT que FROM bitacora", "alta 40 1");
        sql("INSERT INTO bitacora VALUES ('sigue')");
        sql("ROLLBACK");
        filas("SELECT id FROM ped WHERE id >= 40");
        filas("SELECT que FROM bitacora");
        falla("SELECT temporal()");

        // Un programa más largo que una página sobrevive a cerrar y abrir
        String largo = "CREATE FUNCTION larga() RETURNS TEXT AS BEGIN DECLARE s TEXT = ''; "
                + "SET s = 'ñ€😀';\n".repeat(700) + "RETURN s; END";
        sql(largo);
        executor.close();
        executor = SqlCheck.abrir(db);
        filas("SELECT larga(), ventas.final(100), doble(4)", "ñ€😀\t116\t8");
        sql("INSERT INTO ped VALUES (50, 1, 9)");
        filas("SELECT que FROM bitacora", "alta 50 9");
        sql("DROP FUNCTION larga");
        filas("SELECT nombre FROM SYS_OBJETOS WHERE nombre = 'larga'");
        filas("SELECT nombre, tipo FROM SYS_OBJETOS WHERE parte = 0 AND tipo = 'PACKAGE'", "ventas\tPACKAGE");

        falla("DELETE FROM SYS_OBJETOS");
        falla("INSERT INTO sys_objetos VALUES ('a', 'b', 0, 'c')");
        falla("CREATE TABLE sys_objetos (id INT)");
        falla("CREATE TRIGGER x AFTER INSERT ON sys_objetos BEGIN RETURN; END");
    }

    private static void permisos() {

        sql("CREATE USER luis PASSWORD 'secreto-de-luis'");
        sql("GRANT INSERT ON ped TO luis");
        sql("GRANT SELECT ON cli TO luis");
        executor.close();
        executor = SqlCheck.abrir(db);
        sesion = executor.abrirSesion("luis", "secreto-de-luis".toCharArray());
        comprobar(sesion != null, "luis no pudo entrar");

        // El trigger escribe en bitacora aunque luis no pueda
        sql("INSERT INTO ped VALUES (60, 1, 1)");
        prohibido("SELECT * FROM bitacora");

        // Ninguna vía indirecta deja leer ped
        prohibido("SELECT nombre FROM cli WHERE id IN (SELECT cli FROM ped)");
        prohibido("SELECT nombre FROM cli WHERE 1 = 2 AND EXISTS (SELECT id FROM ped)");
        prohibido("SELECT nombre FROM cli JOIN ped ON cli.id = ped.cli");
        prohibido("SELECT suma(1)");
        prohibido("CALL ventas.subir(1)");
        prohibido("INSERT INTO ped VALUES (61, 1, (SELECT total FROM ped WHERE id = 10))");
        prohibido("SELECT * FROM SYS_OBJETOS");
        prohibido("CREATE FUNCTION g() RETURNS INT AS BEGIN RETURN 1; END");
        prohibido("CREATE TRIGGER g AFTER INSERT ON ped BEGIN RETURN; END");
        prohibido("DROP TRIGGER t_ins");
        filas("SELECT doble(4)", "8");

        // SET con valores de la tabla exige SELECT
        executor.close();
        executor = SqlCheck.abrir(db);
        sesion = null;
        sql("GRANT UPDATE ON ped TO luis");
        executor.close();
        executor = SqlCheck.abrir(db);
        sesion = executor.abrirSesion("luis", "secreto-de-luis".toCharArray());
        comprobar(sesion != null, "luis no pudo entrar");
        prohibido("UPDATE ped SET total = 1 / (total - 100)");
        sql("UPDATE ped SET total = 3");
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
        } catch (IllegalArgumentException e) {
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
