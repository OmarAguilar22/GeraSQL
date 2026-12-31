
package com.gerasql.lexer.app;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import com.gerasql.lexer.dto.Token;

public class Lexer {

    private static final Set<String> PALABRAS_RESERVADAS = Set.of(
            "SELECT",
            "WHERE",
            "ORDER",
            "BY",
            "ASC",
            "DESC",
            "AND",
            "OR",
            "IS",
            "NOT",
            "NULL",
            "UPDATE",
            "SET",
            "DELETE",
            "FROM",
            "INSERT",
            "INTO",
            "VALUES",
            "CREATE",
            "TABLE",
            "INT",
            "TEXT"
    );

    private static final Set<String> OPERADORES_DOBLES = Set.of("<=", ">=", "!=", "<>");

    // Lo que puede seguir a los primeros dígitos: 3.14 es DECIMAL y 1.5e10 es FLOAT
    private static final Pattern FRACCION = Pattern.compile("(?:\\.[0-9]+)?([eE][+-]?[0-9]+)?");

    public static List<Token> analizar(String texto) {

        List<Token> tokens = new ArrayList<>();

        int i = 0;

        while (i < texto.length()) {

            char caracter = texto.charAt(i);


            if (Character.isWhitespace(caracter)) {
                i++;
                continue;
            }

            if (texto.startsWith("->", i)) {
                String flecha = texto.startsWith("->>", i) ? "->>" : "->";
                tokens.add(new Token("ARROW", flecha));
                i += flecha.length();
                continue;
            }

            switch (caracter) {

                case '(':
                    tokens.add(new Token("LPAREN", "("));
                    i++;
                    continue;

                case ')':
                    tokens.add(new Token("RPAREN", ")"));
                    i++;
                    continue;

                case ',':
                    tokens.add(new Token("COMMA", ","));
                    i++;
                    continue;

                case ';':
                    tokens.add(new Token("SEMICOLON", ";"));
                    i++;
                    continue;

                case '+':
                    tokens.add(new Token("PLUS", "+"));
                    i++;
                    continue;

                case '-':
                    tokens.add(new Token("MINUS", "-"));
                    i++;
                    continue;

                case '/':
                    tokens.add(new Token("SLASH", "/"));
                    i++;
                    continue;

                case '.':
                    tokens.add(new Token("DOT", "."));
                    i++;
                    continue;

                case '*':
                    tokens.add(new Token("STAR", "*"));
                    i++;
                    continue;
            }


            if (texto.startsWith("||", i)) {
                tokens.add(new Token("CONCAT", "||"));
                i += 2;
                continue;
            }


            if ("=<>!".indexOf(caracter) >= 0) {

                String operador = texto.substring(i, Math.min(i + 2, texto.length()));

                if (!OPERADORES_DOBLES.contains(operador)) {
                    operador = String.valueOf(caracter);
                }

                // Un '!' suelto cae al error de carácter inesperado
                if (!operador.equals("!")) {
                    tokens.add(new Token(operador.equals("=") ? "EQUALS" : "OPERATOR", operador));
                    i += operador.length();
                    continue;
                }
            }


            if (caracter == '\'') {

                i++;

                StringBuilder valor = new StringBuilder();

                // Una comilla dentro del texto se escribe doble
                while (i < texto.length() && (texto.charAt(i) != '\'' || texto.startsWith("''", i))) {
                    valor.append(texto.charAt(i));
                    i += texto.charAt(i) == '\'' ? 2 : 1;
                }


                if (i >= texto.length()) {
                    throw new IllegalArgumentException(
                            "Error léxico: cadena de texto sin cerrar"
                    );
                }

                i++;

                tokens.add(new Token("STRING", valor.toString()));
                continue;
            }


            if (esDigito(caracter)) {

                StringBuilder numero = new StringBuilder();

                while (i < texto.length() && esDigito(texto.charAt(i))) {
                    numero.append(texto.charAt(i));
                    i++;
                }

                Matcher resto = FRACCION.matcher(texto).region(i, texto.length());

                if (resto.lookingAt() && !resto.group().isEmpty()) {
                    tokens.add(new Token(resto.group(1) == null ? "DECIMAL" : "FLOAT", numero + resto.group()));
                    i = resto.end();
                    continue;
                }

                tokens.add(new Token("NUMBER", numero.toString()));
                continue;
            }


            if (Character.isUnicodeIdentifierStart(texto.codePointAt(i)) || caracter == '_') {

                StringBuilder palabra = new StringBuilder();

                while (i < texto.length()) {

                    int actual = texto.codePointAt(i);

                    // Incluye las marcas que en muchos idiomas acompañan a una letra
                    if (actual != '_' && (!Character.isUnicodeIdentifierPart(actual)
                            || Character.isIdentifierIgnorable(actual))) {
                        break;
                    }

                    palabra.appendCodePoint(actual);
                    i += Character.charCount(actual);
                }

                String original = palabra.toString();
                String mayuscula = original.toUpperCase();

                if (PALABRAS_RESERVADAS.contains(mayuscula)) {
                    tokens.add(new Token(mayuscula, original));
                } else {
                    tokens.add(new Token("IDENTIFIER", original));
                }

                continue;
            }


            throw new IllegalArgumentException(
                    "Error léxico: carácter inesperado '" + caracter +
                            "' en posición " + i
            );
        }


        tokens.add(new Token("EOF", ""));

        return tokens;
    }

    public static boolean esDigito(char caracter) {
        return caracter >= '0' && caracter <= '9';
    }
}
