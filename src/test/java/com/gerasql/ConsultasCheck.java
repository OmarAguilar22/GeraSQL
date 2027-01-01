package com.gerasql;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;

// CASE, BETWEEN, DISTINCT, UNION, INSERT ... RETURNING y SHOW COLUMNS. Ejecutar main
public class ConsultasCheck {

    private static Executor executor;

    public static void main(String[] args) throws Exception {

        Path archivo = Files.createTempFile("gsql", ".db");
        Files.delete(archivo);

        try {
            executor = SqlCheck.abrir(archivo);
            sql("CREATE TABLE t (id INT PRIMARY KEY, g TEXT, n INT, d DECIMAL(10,2), f DATE)");
            sql("INSERT INTO t VALUES (1, 'a', 10, 1.50, '2026-01-01'), (2, 'a', 20, 1.5, '2026-02-01'),"
                    + " (3, 'b', NULL, 3, '2026-03-01'), (4, NULL, 10, NULL, NULL), (5, 'b', 10, 7, '2026-01-01')");
            sql("CREATE SEQUENCE s");

            entre();
            caso();
            distinto();
            union();
            devolver();
            columnas();

            // Al reabrir, los programas guardados se vuelven a analizar
            sql("CREATE FUNCTION nivel(x INT) RETURNS TEXT BEGIN"
                    + " IF CASE WHEN x > 5 THEN TRUE ELSE FALSE END THEN RETURN CASE x WHEN 10 THEN 'diez' ELSE 'otro' END; END IF;"
                    + " RETURN 'bajo'; END");
            executor.close();
            executor = SqlCheck.abrir(archivo);
            filas("SELECT nivel(10) AS a, nivel(6) AS b, nivel(1) AS c", "diez\totro\tbajo");
        } finally {
            executor.close();
            Files.delete(archivo);
            Files.deleteIfExists(Path.of(archivo + "-log1"));
        }

        System.out.println("OK");
    }

    private static void entre() {
        filas("SELECT id FROM t WHERE id BETWEEN 2 AND 4 AND n = 10", "4");
        filas("SELECT id FROM t WHERE id NOT BETWEEN 2 AND 4", "1", "5");
        filas("SELECT id FROM t WHERE n BETWEEN 15 AND 5");
        filas("SELECT id FROM t WHERE n NOT BETWEEN 15 AND 30", "1", "4", "5");
        filas("SELECT id FROM t WHERE f BETWEEN '2026-01-15' AND '2026-03-01'", "2", "3");
        filas("SELECT id FROM t WHERE id + 1 BETWEEN 2 AND 3 OR id = 5", "1", "2", "5");
        filas("SELECT g FROM t GROUP BY g HAVING SUM(id) BETWEEN 3 AND 5 ORDER BY g", "NULL", "a");
        contiene("EXPLAIN SELECT id FROM t WHERE id BETWEEN 2 AND 4", sql("EXPLAIN SELECT id FROM t WHERE id >= 2 AND id <= 4"));
        falla("SELECT id FROM t WHERE id BETWEEN 1");
        falla("SELECT id FROM t WHERE id BETWEEN 'a' AND 'b'");

        // El valor se calcula una sola vez, también anidado
        filas("SELECT NEXTVAL('s') BETWEEN 1 AND 1 AS a", "true");
        filas("SELECT NEXTVAL('s') AS a", "2");
        String anidado = "(1 BETWEEN 0 AND 2)";
        for (int i = 0; i < 60; i++) {
            anidado = "(" + anidado + " BETWEEN FALSE AND TRUE)";
        }
        filas("SELECT " + anidado + " AS a", "true");
    }

    private static void caso() {
        filas("SELECT CASE WHEN n > 10 THEN 'alto' WHEN n = 10 THEN 'medio' END AS a FROM t ORDER BY id",
                "medio", "alto", "NULL", "medio", "medio");
        filas("SELECT CASE g WHEN 'a' THEN 1 WHEN 'b' THEN 2.5 ELSE 0 END AS a FROM t ORDER BY id", "1", "1", "2.5", "0", "2.5");
        filas("SELECT SUM(CASE WHEN g = 'a' THEN n ELSE 0 END) AS a FROM t", "30");
        filas("SELECT CASE WHEN COUNT(*) > 1 THEN 'varios' ELSE 'uno' END AS a FROM t GROUP BY g ORDER BY g", "uno", "varios", "varios");
        filas("SELECT CASE WHEN n IS NULL THEN 0 ELSE 1 END AS a, COUNT(*) FROM t"
                + " GROUP BY CASE WHEN n IS NULL THEN 0 ELSE 1 END ORDER BY a", "0\t1", "1\t4");
        filas("SELECT id FROM t ORDER BY CASE WHEN g = 'b' THEN 0 ELSE 1 END, id", "3", "5", "1", "2", "4");
        filas("SELECT CASE WHEN id = 1 THEN f ELSE '2030-12-31' END + 1 AS a FROM t WHERE id < 3", "2026-01-02", "2031-01-01");

        // Solo se calcula la rama elegida, y el operando una vez
        filas("SELECT CASE WHEN id = 1 THEN 0 ELSE 10 / (id - 1) END AS a FROM t WHERE id < 3", "0", "10");
        filas("SELECT CASE NEXTVAL('s') WHEN 99 THEN 'no' WHEN 3 THEN 'si' END AS a", "si");
        filas("SELECT CASE NULL WHEN NULL THEN 'igual' ELSE 'no' END AS a", "no");

        falla("SELECT CASE WHEN n THEN 1 END FROM t");
        falla("SELECT CASE WHEN n = 1 THEN 1 ELSE 'x' END FROM t");
        falla("SELECT CASE END");
        falla("SELECT CASE WHEN n = 1 THEN 1 FROM t");
        falla("SELECT " + "CASE WHEN TRUE THEN ".repeat(150) + "1" + " END".repeat(150));
    }

    private static void distinto() {
        filas("SELECT DISTINCT g FROM t ORDER BY g", "NULL", "a", "b");
        filas("SELECT DISTINCT d FROM t WHERE id < 3", "1.50");
        filas("SELECT DISTINCT n FROM t ORDER BY n DESC LIMIT 1 OFFSET 1", "10");
        filas("SELECT DISTINCT g, n FROM t WHERE g = 'a' ORDER BY t.n", "a\t10", "a\t20");
        filas("SELECT DISTINCT n + 1 AS m FROM t WHERE n IS NOT NULL ORDER BY m", "11", "21");
        filas("SELECT DISTINCT COUNT(*) FROM t GROUP BY g", "2", "1");
        filas("SELECT COUNT(DISTINCT n), COUNT(n), SUM(DISTINCT n), COUNT(DISTINCT d) FROM t", "2\t4\t30\t3");
        filas("SELECT g, COUNT(DISTINCT n) FROM t GROUP BY g ORDER BY g", "NULL\t1", "a\t2", "b\t1");
        filas("SELECT COUNT(*) FROM t WHERE id IN (SELECT DISTINCT n / 10 FROM t)", "2");
        falla("SELECT DISTINCT g FROM t ORDER BY id");
        falla("SELECT COUNT(DISTINCT *) FROM t");
    }

    private static void union() {
        filas("SELECT 1 AS a UNION SELECT 1", "1");
        filas("SELECT 1 AS a UNION ALL SELECT 1", "1", "1");
        filas("SELECT 1 AS a UNION ALL SELECT 1 UNION SELECT 2", "1", "2");
        filas("SELECT 1 AS a UNION SELECT 1 UNION ALL SELECT 1", "1", "1");
        filas("SELECT g AS x FROM t UNION SELECT 'z' ORDER BY x DESC LIMIT 2", "z", "b");
        filas("SELECT id AS x FROM t UNION ALL SELECT id FROM t ORDER BY x LIMIT 3 OFFSET 1", "1", "2", "2");
        filas("SELECT id FROM t UNION ALL SELECT id FROM t LIMIT 6 OFFSET 4", "5", "1", "2", "3", "4", "5");
        filas("SELECT 1 AS a UNION SELECT 1.0 UNION SELECT 2.5 ORDER BY a", "1", "2.5");
        filas("SELECT NULL AS a UNION SELECT 3 ORDER BY a", "NULL", "3");
        filas("SELECT id FROM t WHERE id IN (SELECT 1 UNION SELECT 4)", "1", "4");
        filas("SELECT id FROM t WHERE EXISTS (SELECT 1 FROM t x WHERE x.id = t.id AND x.id = 2 UNION ALL SELECT 1 WHERE t.id = 3)", "2", "3");
        filas("SELECT 1 AS a WHERE 1 = 2");
        filas("SELECT COUNT(*) AS a WHERE 1 = 2", "0");
        filas("SELECT 1 AS a WHERE 1 = 1 UNION ALL SELECT 2 WHERE NULL", "1");
        sql("CREATE TABLE u (id INT, g TEXT)");
        sql("INSERT INTO u SELECT id, g FROM t WHERE id = 1 UNION ALL SELECT 50, 'z'");
        filas("SELECT * FROM u", "1\ta", "50\tz");
        falla("SELECT 1 UNION SELECT 1, 2");
        falla("SELECT 1 UNION SELECT 'a'");
        falla("SELECT id AS x FROM t UNION SELECT id FROM t ORDER BY n");
        falla("SELECT id FROM t ORDER BY id UNION SELECT 1");
        falla("SELECT 1 UNION");
    }

    private static void devolver() {

        sql("CREATE TABLE r (id SERIAL PRIMARY KEY, s TEXT, d DECIMAL(5,2) DEFAULT 1)");
        filas("INSERT INTO r (s) VALUES ('a') RETURNING id", "1");
        filas("INSERT INTO r (s) VALUES ('b'), ('c') RETURNING *", "2\tb\t1.00", "3\tc\t1.00");
        filas("INSERT INTO r (s) SELECT g FROM t WHERE id = 1 RETURNING id * 10 AS x, UPPER(r.s) AS y", "40\tA");
        filas("INSERT INTO r (s) SELECT g FROM t WHERE id = 99 RETURNING id");

        // Ve lo que cambió el trigger, y si RETURNING falla no se inserta nada
        sql("CREATE TRIGGER mayus BEFORE INSERT ON r BEGIN SET NEW.s = UPPER(NEW.s); END");
        filas("INSERT INTO r (s) VALUES ('q') RETURNING s", "Q");
        falla("INSERT INTO r (id, s) VALUES (70, 'x') RETURNING 1 / (id - 70)");
        falla("INSERT INTO r (id, s) VALUES (71, 'x') RETURNING nada");
        falla("INSERT INTO r (id, s) VALUES (72, 'x') RETURNING COUNT(*)");
        filas("SELECT COUNT(*) FROM r WHERE id >= 70", "0");
        falla("DO BEGIN INSERT INTO r (s) VALUES ('x') RETURNING id; END");

        // Hace falta poder leer la tabla
        sql("CREATE USER ana PASSWORD 'secreto-de-ana'");
        sql("CREATE TABLE p (id INT)");
        sql("GRANT INSERT ON p TO ana");
        Executor.Sesion ana = executor.abrirSesion("ana", "secreto-de-ana".toCharArray());
        ana.execute("INSERT INTO p VALUES (1)", x -> { });
        try {
            ana.execute("INSERT INTO p VALUES (2) RETURNING id", x -> { });
            throw new AssertionError("RETURNING debía pedir SELECT");
        } catch (SecurityException e) {
            // esperado
        }
        filas("SELECT id FROM p", "1");

        // Los conectores reciben filas, no un mensaje
        ana.setJson(true);
        sql("GRANT SELECT ON p TO ana");
        igual("[[\"id\",\"INT\"]]\n[3]", json(ana, "INSERT INTO p VALUES (3) RETURNING id"));
        igual("[[\"tabla\",\"TEXT\"],[\"columna\",\"TEXT\"],[\"tipo\",\"TEXT\"],[\"admite_null\",\"BOOL\"],"
                + "[\"defecto\",\"TEXT\"],[\"clave_primaria\",\"INT\"]]\n[\"P\",\"id\",\"INT\",true,null,null]", json(ana, "SHOW COLUMNS"));
        ana.close();
    }

    private static void columnas() {
        sql("CREATE TABLE k (a INT, b VARCHAR(5) NOT NULL, c INT DEFAULT 7, PRIMARY KEY (c, a))");
        String todas = sql("SHOW COLUMNS");
        List<String> k = todas.lines().filter(l -> l.startsWith("K\t")).map(String::strip).toList();
        igual(List.of("K\ta\tINT\tfalse\tNULL\t2", "K\tb\tVARCHAR(5)\tfalse\tNULL\tNULL", "K\tc\tINT\tfalse\t7\t1").toString(), k.toString());
        igual("false", String.valueOf(todas.contains("SYS_")));
    }

    private static String json(Executor.Sesion sesion, String consulta) {
        StringBuilder salida = new StringBuilder();
        Consumer<String> destino = salida::append;
        sesion.execute(consulta, destino);
        return salida.toString();
    }

    private static String sql(String consulta) {
        return executor.execute(consulta);
    }

    private static void contiene(String consulta, String esperado) {
        igual(esperado, sql(consulta));
    }

    private static void filas(String consulta, String... esperadas) {
        igual(consulta + Arrays.asList(esperadas), consulta + sql(consulta).lines().skip(2).map(String::strip).toList());
    }

    private static void falla(String consulta) {
        try {
            sql(consulta);
        } catch (IllegalArgumentException e) {
            return;
        }
        throw new AssertionError("Debió fallar: " + consulta);
    }

    private static void igual(String esperado, String actual) {
        if (!esperado.equals(actual)) {
            throw new AssertionError("Esperado <" + esperado + "> pero fue <" + actual + ">");
        }
    }
}
