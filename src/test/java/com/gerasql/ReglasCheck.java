package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;

// CHECK, GRANT EXECUTE, textos en DECIMAL, TIMESTAMP con CURRENT_TIMESTAMP y archivos de inicio. Ejecutar main
public class ReglasCheck {

    private static final char[] CLAVE = "una-clave-de-ana".toCharArray();

    private static Executor executor;

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");
        Path db = carpeta.resolve("prueba.db");

        try {
            executor = SqlCheck.abrir(db);
            conversiones();
            checks();

            // Se guardan en el archivo
            executor.close();
            executor = SqlCheck.abrir(db);
            falla("CHECK_2", "INSERT INTO p VALUES (9, 'x', -1, 1)");
            exportar(carpeta);

            ejecutar();
            executor.close();
            executor = SqlCheck.abrir(db);
            igual("3", ana("SELECT COUNT(*) FROM p WHERE id < 100"));
            inicio(carpeta);
        } finally {
            executor.close();
            try (var archivos = Files.walk(carpeta)) {
                for (Path archivo : archivos.sorted(Comparator.reverseOrder()).toList()) {
                    Files.delete(archivo);
                }
            }
        }

        System.out.println("OK");
    }

    private static void conversiones() {

        sql("CREATE TABLE c (d DECIMAL(10,2), t TIMESTAMP DEFAULT CURRENT_TIMESTAMP, n INT, f FLOAT)");
        sql("INSERT INTO c (d) VALUES ('89.50')");
        sql("UPDATE c SET d = '90.25' WHERE d = '89.5'");
        igual("90.25\ttrue", sql("SELECT d, t IS NOT NULL FROM c"));

        falla("No se puede convertir", "INSERT INTO c (d) VALUES ('abc')");
        falla("fuera de rango", "INSERT INTO c (d) VALUES ('123456789.00')");

        // Solo DECIMAL: los conectores entregan los demás números como números
        falla("requiere INT", "INSERT INTO c (n) VALUES ('1')");
        falla("requiere FLOAT", "INSERT INTO c (f) VALUES ('1.5')");
    }

    private static void checks() {

        sql("CREATE TABLE p (id INT PRIMARY KEY, nombre TEXT CHECK (LENGTH(nombre) > 0 AND nombre <> 'it''s'), "
                + "precio DECIMAL(10,2) CHECK (precio >= 0), hay INT, CONSTRAINT tope CHECK (hay BETWEEN 0 AND 10 OR hay IS NULL))");
        sql("INSERT INTO p VALUES (1, 'a', 1, 5), (2, NULL, NULL, NULL)");

        falla("CHECK_1 de P", "INSERT INTO p VALUES (3, '', 1, 1)");
        falla("CHECK_1 de P", "INSERT INTO p VALUES (3, 'it''s', 1, 1)");
        falla("CHECK_2 de P: precio >= 0", "INSERT INTO p VALUES (3, 'c', 1, 1), (4, 'd', -1, 1)");
        falla("TOPE", "UPDATE p SET hay = hay + 6");
        igual("2", sql("SELECT COUNT(*) FROM p"));
        igual("5", sql("SELECT hay FROM p WHERE id = 1"));

        // Se comprueba lo que deja un trigger, no lo que se escribió
        sql("CREATE TRIGGER sube BEFORE INSERT ON p BEGIN IF NEW.id = 7 THEN SET NEW.hay = 99; END IF; END;");
        falla("TOPE", "INSERT INTO p VALUES (7, 'g', 1, 1)");
        sql("DROP TRIGGER sube");

        falla("CHECK_3", "ALTER TABLE p ADD CHECK (hay > 5)");
        falla("ya existe", "ALTER TABLE p ADD CONSTRAINT Tope CHECK (hay > 0)");
        falla("debe ser una condición", "ALTER TABLE p ADD CHECK (hay + 1)");
        falla("No existe la columna", "ALTER TABLE p ADD CHECK (otra > 1)");
        falla("solo admite", "ALTER TABLE p ADD CHECK (hay > (SELECT 1))");
        falla("solo admite", "ALTER TABLE p ADD CHECK (NEXTVAL('s') > 1)");
        falla("DROP CONSTRAINT TOPE", "ALTER TABLE p DROP COLUMN hay");
        falla("DROP CONSTRAINT TOPE", "ALTER TABLE p RENAME hay TO quedan");
        falla("DROP CONSTRAINT CHECK_2", "ALTER TABLE p ALTER precio TYPE TEXT");
        falla("TOPE", "INSERT INTO p VALUES (3, 'c', 1, 11)");

        sql("ALTER TABLE p ADD COLUMN extra INT DEFAULT 1 CHECK (extra > 0)");
        falla("CHECK_3", "UPDATE p SET extra = 0");
        sql("ALTER TABLE p DROP CONSTRAINT check_3");
        sql("ALTER TABLE p DROP COLUMN extra");
        falla("No existe el CHECK", "ALTER TABLE p DROP CONSTRAINT check_3");
        comprobar(sql("SHOW CHECKS").contains("P\tTOPE\thay BETWEEN 0 AND 10 OR hay IS NULL"), sql("SHOW CHECKS"));

        // Siguen valiendo como nombres
        sql("CREATE TABLE nombres (check INT, constraint INT)");
        sql("DROP TABLE nombres");
    }

    private static void exportar(Path carpeta) throws Exception {

        Path copia = carpeta.resolve("copia.sql");
        Respaldo.exportar(executor, copia);

        try (Executor otra = SqlCheck.abrir(carpeta.resolve("otra.db"))) {
            Respaldo.importar(otra, copia);
            comprobar(otra.execute("SHOW CHECKS").equals(sql("SHOW CHECKS")), otra.execute("SHOW CHECKS"));
        }
    }

    private static void ejecutar() {

        sql("CREATE PROCEDURE poner(cual INT) AS BEGIN INSERT INTO p (id, nombre, hay) VALUES (cual, 'p', 1); END;");
        sql("CREATE FUNCTION cuantos() RETURNS INT AS BEGIN RETURN (SELECT COUNT(*) FROM p); END;");
        sql("CREATE PACKAGE paq AS PROCEDURE quitar(cual INT) AS BEGIN DELETE FROM p WHERE id = cual; END; END;");
        sql("CREATE USER ana PASSWORD '" + new String(CLAVE) + "'");
        sql("CREATE USER eva PASSWORD '" + new String(CLAVE) + "'");

        // Sin el permiso todo sigue igual: también cuenta lo que puede quien llama
        ana("CALL poner(3)", "no tiene permiso de INSERT");

        sql("GRANT EXECUTE ON poner TO ana");
        ana("CALL poner(3)");
        ana("INSERT INTO p (id) VALUES (4)", "no tiene permiso");
        ana("SELECT cuantos()", "no tiene permiso");
        ana("GRANT EXECUTE ON poner TO eva", "no es dueño");
        ana("CALL paq.quitar(3)", "no tiene permiso");

        sql("GRANT EXECUTE ON cuantos TO ana");
        sql("GRANT EXECUTE ON paq TO ana");
        ana("SELECT cuantos()");
        ana("CALL paq.quitar(3)");
        ana("CALL poner(3)");

        // ALL es de tablas, y una tabla con el mismo nombre no toca el permiso del programa
        sql("CREATE TABLE poner (id INT)");
        sql("GRANT ALL ON poner TO ana");
        sql("DROP TABLE poner");
        ana("CALL poner(4)");
        sql("DELETE FROM p WHERE id = 4");

        // Un programa de eva no le presta a ana más de lo que eva puede
        sql("GRANT CREATE PROCEDURE TO eva");
        como("EVA", "CREATE PROCEDURE ajeno() AS BEGIN DELETE FROM p; END;");
        como("EVA", "GRANT EXECUTE ON ajeno TO ana");
        ana("CALL ajeno()", "EVA no tiene permiso");

        // Reemplazar lo conserva; borrar, no
        sql("CREATE OR REPLACE PROCEDURE poner(cual INT) AS BEGIN INSERT INTO p (id, nombre) VALUES (cual, 'z'); END;");
        ana("CALL poner(100)");
        sql("REVOKE EXECUTE ON cuantos FROM ana");
        ana("SELECT cuantos()", "no tiene permiso");
        sql("DROP PROCEDURE poner");
        sql("CREATE PROCEDURE poner(cual INT) AS BEGIN INSERT INTO p (id) VALUES (cual); END;");
        ana("CALL poner(101)", "no tiene permiso");
        falla("No existe el programa", "GRANT EXECUTE ON nada TO ana");

        sql("GRANT SELECT ON p TO ana");
    }

    private static void inicio(Path carpeta) throws Exception {

        Path inicio = Files.createDirectory(carpeta.resolve("inicio"));
        Files.writeString(inicio.resolve("2.sql"), "GRANT SELECT\n    ON t TO leo;\n");
        Files.writeString(inicio.resolve("1.sql"), "-- Comentario\nCREATE TABLE t (id INT);\n"
                + "CREATE PROCEDURE p() AS\nBEGIN\n    DELETE FROM t;\nEND;\n/\nCREATE USER leo PASSWORD 'otra-clave-larga';");
        Files.writeString(inicio.resolve("leeme.txt"), "no es SQL");

        try (Executor nueva = SqlCheck.abrir(carpeta.resolve("nueva.db"))) {
            Respaldo.iniciar(nueva, inicio);
            comprobar(nueva.execute("SHOW COLUMNS").contains("T\tid"), "Falta la tabla");

            try {
                Respaldo.iniciar(nueva, inicio);
                throw new AssertionError("Debió fallar");
            } catch (IllegalArgumentException e) {
                comprobar(e.getMessage().contains("1.sql") && e.getMessage().contains("Línea 2"), e.getMessage());
            }
        }
    }

    private static String sql(String consulta) {
        return executor.execute(consulta);
    }

    private static String ana(String consulta) {
        return como("ANA", consulta);
    }

    private static void ana(String consulta, String error) {
        try {
            ana(consulta);
        } catch (RuntimeException e) {
            comprobar(e.getMessage().contains(error), consulta + ": " + e.getMessage());
            return;
        }
        throw new AssertionError("Debió fallar: " + consulta);
    }

    private static String como(String usuario, String consulta) {
        return executor.abrirSesion(usuario, CLAVE.clone()).execute(consulta);
    }

    private static void falla(String error, String consulta) {
        try {
            sql(consulta);
        } catch (RuntimeException e) {
            comprobar(String.valueOf(e.getMessage()).contains(error), consulta + ": " + e.getMessage());
            return;
        }
        throw new AssertionError("Debió fallar: " + consulta);
    }

    private static void igual(String esperado, String actual) {
        String ultima = List.of(actual.strip().split("\n")).getLast().strip();
        comprobar(ultima.equals(esperado), actual);
    }

    private static void comprobar(boolean condicion, String mensaje) {
        if (!condicion) {
            throw new AssertionError(mensaje);
        }
    }
}
