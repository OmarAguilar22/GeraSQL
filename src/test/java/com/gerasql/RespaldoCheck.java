package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

// Exportar, importar en otra base y que quede todo igual. Ejecutar main
public class RespaldoCheck {

    public static void main(String[] args) throws Exception {

        Path carpeta = Files.createTempDirectory("gerasql");
        Path copia = carpeta.resolve("copia.sql");
        Path otraCopia = carpeta.resolve("otra.sql");

        try {

            try (Executor origen = SqlCheck.abrir(carpeta.resolve("a.db"))) {

                llenar(origen);
                Respaldo.exportar(origen, copia);
                falla("ya existe", () -> Respaldo.exportar(origen, copia));

                // Solo un administrador, y sin dejar un archivo a medias
                Path robada = carpeta.resolve("robada.sql");
                origen.execute("CREATE USER ana PASSWORD 'secreto-de-ana'");
                Conexion ana = origen.abrirSesion("ana", "secreto-de-ana".toCharArray());
                falla("ana exporta", () -> Respaldo.exportar(ana, robada));
                comprobar(!Files.exists(robada), "quedó un archivo a medias");
            }

            try (Executor destino = SqlCheck.abrir(carpeta.resolve("b.db"))) {

                // Un error al final no deja nada
                String texto = Files.readString(copia);
                Path mala = Files.writeString(carpeta.resolve("mala.sql"), texto + "INSERT INTO NADA VALUES (1);");
                falla("importar con un error", () -> Respaldo.importar(destino, mala));
                falla("no debía quedar nada", () -> destino.execute("SELECT * FROM tipos"));
                comprobar(!destino.isEnTransaccion(), "quedó una transacción abierta");

                Path commit = Files.writeString(carpeta.resolve("commit.sql"), "CREATE TABLE z (a INT); COMMIT;");
                falla("COMMIT en el archivo", () -> Respaldo.importar(destino, commit));
                falla("la tabla z", () -> destino.execute("SELECT * FROM z"));

                destino.execute("SET TIME ZONE 'Asia/Tokyo'");
                Respaldo.importar(destino, copia);

                // Volver a exportar da lo mismo
                Respaldo.exportar(destino, otraCopia);
                comprobar(Files.readString(otraCopia).equals(texto), "la segunda copia es distinta");

                // Las reglas siguen funcionando
                falla("clave repetida", () -> destino.execute("INSERT INTO padre VALUES (1, 'x')"));
                falla("clave foránea", () -> destino.execute("INSERT INTO hijo VALUES (9, 77)"));
                falla("UNIQUE", () -> destino.execute("INSERT INTO padre VALUES (8, 'uno')"));
                falla("NOT NULL", () -> destino.execute("INSERT INTO padre VALUES (8, NULL)"));
                comprobar(destino.execute("SELECT menos(5) FROM padre WHERE id = 1").contains("8"), "la función");
                comprobar(destino.execute("SELECT COUNT(*) FROM registro").endsWith("1\t"), "el trigger actuó al importar");
                destino.execute("INSERT INTO hijo VALUES (3, 1)");
                comprobar(destino.execute("SELECT COUNT(*) FROM registro").endsWith("2\t"), "el trigger no actúa");
                destino.execute("DELETE FROM padre WHERE id = 1");
                comprobar(destino.execute("SELECT COUNT(*) FROM hijo").endsWith("0\t"), "borrado en cascada");
            }

            // Un archivo escrito a mano
            try (Executor manual = SqlCheck.abrir(carpeta.resolve("c.db"))) {
                Path archivo = Files.writeString(carpeta.resolve("manual.sql"),
                        "\uFEFF-- hola; 'qué tal\r\nCREATE TABLE m (a INT,\r\n b TEXT);\r\n\r\n--\r\n"
                                + "insert into m values (5--3, 'a;b''c--d\r\n;');\nINSERT INTO m VALUES (2, '')");
                comprobar(Respaldo.importar(manual, archivo) == 3, "instrucciones");
                comprobar(manual.execute("SELECT a FROM m WHERE b = 'a;b''c--d\r\n;'").contains("8"), "texto con ;");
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

    private static void llenar(Conexion c) {

        c.execute("SET TIME ZONE 'America/Mexico_City'");

        for (String sql : List.of(
                // El hijo va antes que el padre por orden alfabético, y uno se apunta a sí mismo
                "CREATE TABLE padre (id INT PRIMARY KEY, s TEXT NOT NULL UNIQUE)",
                "CREATE TABLE hijo (id INT PRIMARY KEY, p INT REFERENCES padre(id) ON DELETE CASCADE)",
                "CREATE TABLE arbol (id INT PRIMARY KEY, sube INT REFERENCES arbol(id))",
                "CREATE TABLE registro (id INT)",
                "CREATE TABLE tipos (i INT, d DECIMAL(12,3), l DECIMAL, f FLOAT, t TEXT, b BOOLEAN, da DATE, ts TIMESTAMP, "
                        + "tz TIMESTAMPTZ, u UUID, j JSON, bl BLOB)",
                "CREATE INDEX dos ON tipos (d, t)",
                "INSERT INTO tipos VALUES (-5, 1.5, 12345678901234567890.5, 1e-300, 'it''s; ñ 😀\n-- no\r\n\u0001', TRUE, "
                        + "'1899-12-31', '2024-01-01 10:00:00.123456789', '1900-01-01 00:00:00', "
                        + "'123e4567-e89b-12d3-a456-426614174000', '{\"a\": \"''\\n\"}', X'00ff')",
                "INSERT INTO tipos (f, t) VALUES (0.1, '" + "largo ñ'';".repeat(2000) + "')",
                "INSERT INTO tipos (f) VALUES (-1.7976931348623157e308)",
                "CREATE FUNCTION menos(x INT) RETURNS INT AS BEGIN DECLARE y INT = x--3; IF y > 0 THEN RETURN y; END IF; RETURN 0; END",
                "CREATE TRIGGER anota AFTER INSERT ON hijo BEGIN INSERT INTO registro VALUES (NEW.id); END",
                "INSERT INTO padre VALUES (1, 'uno')",
                "INSERT INTO hijo VALUES (2, 1)",
                "INSERT INTO arbol VALUES (1, NULL)",
                "INSERT INTO arbol VALUES (2, 1)",
                "CREATE JOB limpia SCHEDULE '0 3 * * *' AS DELETE FROM registro WHERE id < 0"
        )) {
            c.execute(sql);
        }
    }

    private interface Accion {
        void hacer() throws Exception;
    }

    private static void falla(String caso, Accion accion) throws Exception {
        try {
            accion.hacer();
        } catch (IllegalArgumentException | SecurityException e) {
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
