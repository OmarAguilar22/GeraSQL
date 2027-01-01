package com.gerasql.storage;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Como jsonb: se valida al guardarlo, sin espacios, con las claves en orden y la última si se repite.
// texto es siempre la forma normalizada, así que dos valores iguales tienen el mismo texto
public record Json(String texto) {

    private static final int MAX_NIVELES = 100;
    private static final Pattern NUMERO = Pattern.compile("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?");

    static Json leer(String texto) {

        Lector lector = new Lector(texto);
        String normal = lector.valor(0);

        lector.saltarEspacios();

        if (lector.i != texto.length()) {
            throw lector.error();
        }

        return new Json(normal);
    }

    // Campo de un objeto (String) o posición de una lista (Integer, negativa desde el final). null si no está
    public Json buscar(Object clave) {

        Lector lector = new Lector(texto);

        if (clave instanceof String nombre && texto.startsWith("{")) {
            String valor = lector.objeto(0).get(nombre);
            return valor == null ? null : new Json(valor);
        }

        if (clave instanceof Integer posicion && texto.startsWith("[")) {
            List<String> lista = lector.lista(0);
            int i = posicion < 0 ? lista.size() + posicion : posicion;
            return i < 0 || i >= lista.size() ? null : new Json(lista.get(i));
        }

        return null;
    }

    // Los elementos de una lista
    public List<Json> elementos() {
        return new Lector(texto).lista(0).stream().map(Json::new).toList();
    }

    // El contenido si es un texto, el JSON si es otra cosa, y null si es null
    public String comoTexto() {
        return texto.equals("null") ? null : texto.startsWith("\"") ? new Lector(texto).cadena() : texto;
    }

    // Un texto cualquiera, escrito como cadena JSON
    public static String cadena(String texto) {
        StringBuilder salida = new StringBuilder();
        Lector.escribir(salida, texto);
        return salida.toString();
    }

    @Override
    public String toString() {
        return texto;
    }

    private static class Lector {

        private final String texto;
        private int i;

        Lector(String texto) {
            this.texto = texto;
        }

        IllegalArgumentException error() {
            return new IllegalArgumentException("JSON no válido en la posición " + i);
        }

        void saltarEspacios() {
            while (i < texto.length() && " \t\r\n".indexOf(texto.charAt(i)) >= 0) {
                i++;
            }
        }

        private boolean avanzarSi(char esperado) {
            saltarEspacios();
            if (i < texto.length() && texto.charAt(i) == esperado) {
                i++;
                return true;
            }
            return false;
        }

        private void exigir(char esperado) {
            if (!avanzarSi(esperado)) {
                throw error();
            }
        }

        String valor(int nivel) {

            if (nivel > MAX_NIVELES) {
                throw new IllegalArgumentException("El JSON supera los " + MAX_NIVELES + " niveles");
            }

            saltarEspacios();

            if (i == texto.length()) {
                throw error();
            }

            switch (texto.charAt(i)) {

                case '{' -> {
                    StringBuilder salida = new StringBuilder("{");
                    objeto(nivel).forEach((clave, valor) -> {
                        salida.append(salida.length() == 1 ? "" : ",");
                        escribir(salida, clave);
                        salida.append(':').append(valor);
                    });
                    return salida.append('}').toString();
                }

                case '[' -> {
                    return "[" + String.join(",", lista(nivel)) + "]";
                }

                case '"' -> {
                    StringBuilder salida = new StringBuilder();
                    escribir(salida, cadena());
                    return salida.toString();
                }

                default -> {

                    for (String palabra : new String[]{"true", "false", "null"}) {
                        if (texto.startsWith(palabra, i)) {
                            i += palabra.length();
                            return palabra;
                        }
                    }

                    Matcher numero = NUMERO.matcher(texto).region(i, texto.length());

                    if (!numero.lookingAt()) {
                        throw error();
                    }

                    i = numero.end();
                    return numero.group();
                }
            }
        }

        Map<String, String> objeto(int nivel) {

            Map<String, String> campos = new TreeMap<>();

            exigir('{');

            if (avanzarSi('}')) {
                return campos;
            }

            do {
                saltarEspacios();
                String clave = cadena();
                exigir(':');
                campos.put(clave, valor(nivel + 1));
            } while (avanzarSi(','));

            exigir('}');

            return campos;
        }

        List<String> lista(int nivel) {

            List<String> valores = new ArrayList<>();

            exigir('[');

            if (avanzarSi(']')) {
                return valores;
            }

            do {
                valores.add(valor(nivel + 1));
            } while (avanzarSi(','));

            exigir(']');

            return valores;
        }

        String cadena() {

            if (i == texto.length() || texto.charAt(i++) != '"') {
                throw error();
            }

            StringBuilder salida = new StringBuilder();

            while (i < texto.length()) {

                char c = texto.charAt(i++);

                if (c == '"') {
                    return salida.toString();
                }

                if (c < ' ') {
                    throw error();
                }

                if (c != '\\') {
                    salida.append(c);
                    continue;
                }

                if (i == texto.length()) {
                    throw error();
                }

                char escape = texto.charAt(i++);

                switch (escape) {
                    case '"', '\\', '/' -> salida.append(escape);
                    case 'b' -> salida.append('\b');
                    case 'f' -> salida.append('\f');
                    case 'n' -> salida.append('\n');
                    case 'r' -> salida.append('\r');
                    case 't' -> salida.append('\t');
                    case 'u' -> {
                        if (i + 4 > texto.length()
                                || !texto.substring(i, i + 4).matches("[0-9a-fA-F]{4}")) {
                            throw error();
                        }
                        salida.append((char) Integer.parseInt(texto.substring(i, i + 4), 16));
                        i += 4;
                    }
                    default -> throw error();
                }
            }

            throw error();
        }

        private static void escribir(StringBuilder salida, String cadena) {

            salida.append('"');

            for (int k = 0; k < cadena.length(); k++) {

                char c = cadena.charAt(k);

                // Medio carácter suelto no se puede guardar en UTF-8
                boolean suelto = Character.isHighSurrogate(c)
                        && (k + 1 == cadena.length() || !Character.isLowSurrogate(cadena.charAt(k + 1)))
                        || Character.isLowSurrogate(c) && (k == 0 || !Character.isHighSurrogate(cadena.charAt(k - 1)));

                if (c == '"' || c == '\\') {
                    salida.append('\\').append(c);
                } else if (c == '\n') {
                    salida.append("\\n");
                } else if (c < ' ' || suelto) {
                    salida.append(String.format("\\u%04x", (int) c));
                } else {
                    salida.append(c);
                }
            }

            salida.append('"');
        }
    }
}
