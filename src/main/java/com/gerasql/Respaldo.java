package com.gerasql;

import com.gerasql.lexer.app.Lexer;
import com.gerasql.parser.app.Parser;
import com.gerasql.storage.Pager;

import java.io.IOException;
import java.io.Reader;
import java.io.UncheckedIOException;
import java.io.Writer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

// Exporta e importa la base en un archivo SQL del equipo del cliente, también si está conectado por red
class Respaldo {

    // Lo que puede llevar ";" dentro
    static final Pattern PROGRAMA = Pattern.compile(
            "CREATE\\s+(OR\\s+REPLACE\\s+)?(FUNCTION|PROCEDURE|PACKAGE|TRIGGER)\\b|(DO|DECLARE)\\b", Pattern.CASE_INSENSITIVE
    );

    private static final Pattern TRANSACCION = Pattern.compile("(BEGIN|COMMIT|ROLLBACK)\\b", Pattern.CASE_INSENSITIVE);

    static void exportar(Conexion conexion, Path archivo) throws IOException {

        if (Files.exists(archivo)) {
            throw new IllegalArgumentException("Ya existe " + archivo);
        }

        // Los datos van sin cifrar: que no los pueda leer otro usuario del equipo
        Pager.guardarSecreto(archivo, "");

        try (Writer salida = Files.newBufferedWriter(archivo)) {

            conexion.execute("EXPORT DATABASE", parte -> {
                try {
                    salida.write(parte);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });

        } catch (IOException | RuntimeException e) {
            // Una copia a medias parecería buena
            Files.deleteIfExists(archivo);
            throw e;
        }
    }

    // Todo o nada. Devuelve cuántas instrucciones ejecutó.
    // shortcut: va en una sola transacción, que debe caber en memoria; importar por partes si no cabe
    static int importar(Conexion conexion, Path archivo) throws IOException {

        if (!Files.isRegularFile(archivo)) {
            throw new IllegalArgumentException("No existe el archivo " + archivo);
        }

        try (Reader entrada = Files.newBufferedReader(archivo)) {

            conexion.execute("BEGIN");

            try {
                int cantidad = ejecutar(conexion, entrada);
                conexion.execute("COMMIT");
                return cantidad;
            } catch (UncheckedIOException e) {
                // Sin conexión: el servidor ya la deshizo
                throw e;
            } catch (IOException | RuntimeException e) {
                if (conexion.isEnTransaccion()) {
                    conexion.execute("ROLLBACK");
                }
                throw new IllegalArgumentException("No se importó nada. " + e.getMessage(), e);
            }
        }
    }

    // Al crear la base. Sin transacción: dentro de una no se pueden crear usuarios
    static void iniciar(Conexion conexion, Path carpeta) throws IOException {

        List<Path> archivos;

        try (Stream<Path> todos = Files.list(carpeta)) {
            archivos = todos.filter(a -> a.toString().endsWith(".sql")).sorted().toList();
        }

        for (Path archivo : archivos) {
            try (Reader entrada = Files.newBufferedReader(archivo)) {
                System.out.println(archivo.getFileName() + ": " + ejecutar(conexion, entrada) + " instrucciones");
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(archivo + ": " + e.getMessage()
                        + ". La base quedó a medias: corrige el archivo, bórrala y empieza de nuevo", e);
            }
        }
    }

    private static int ejecutar(Conexion conexion, Reader entrada) throws IOException {

        StringBuilder sql = new StringBuilder();
        boolean enTexto = false;
        int cantidad = 0;
        int linea = 1;
        int inicio = 1;

        for (int c = entrada.read(); c != -1; c = entrada.read()) {

            linea += c == '\n' ? 1 : 0;

            // Entre instrucciones no cuentan los espacios, la marca de UTF-8 de Windows
            // ni la / con que la consola termina un programa
            if (sql.isEmpty() && (Character.isWhitespace(c) || c == '\uFEFF' || c == '/')) {
                continue;
            }

            inicio = sql.isEmpty() ? linea : inicio;
            sql.append((char) c);

            // Comentarios solo entre instrucciones: dentro, "--" son dos restas
            if (sql.length() == 2 && sql.toString().equals("--")) {
                while (c != '\n' && c != -1) {
                    c = entrada.read();
                }
                linea++;
                sql.setLength(0);
                continue;
            }

            // Una comilla doble cierra y vuelve a abrir: da lo mismo
            enTexto = enTexto != (c == '\'');

            if (c != ';' || enTexto) {
                continue;
            }

            if (!PROGRAMA.matcher(sql).lookingAt() || estaCompleto(sql.toString())) {
                ejecutar(conexion, sql.toString(), inicio);
                sql.setLength(0);
                cantidad++;
            }
        }

        if (!sql.isEmpty()) {
            ejecutar(conexion, sql.toString(), inicio);
            cantidad++;
        }

        return cantidad;
    }

    private static void ejecutar(Conexion conexion, String sql, int linea) {

        // Dejarían la importación a medias
        if (TRANSACCION.matcher(sql).lookingAt()) {
            throw new IllegalArgumentException("Línea " + linea
                    + ": el archivo no puede llevar BEGIN, COMMIT ni ROLLBACK");
        }

        try {
            conexion.execute(sql, parte -> { });
        } catch (UncheckedIOException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Línea " + linea + ": " + e.getMessage(), e);
        }
    }

    static boolean estaCompleto(String sql) {
        try {
            new Parser(Lexer.analizar(sql)).parse();
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
