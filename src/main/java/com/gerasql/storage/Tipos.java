package com.gerasql.storage;

import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeFormatterBuilder;
import java.time.temporal.ChronoField;
import java.util.Arrays;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

// Todo lo que depende del tipo de un valor. Cada tipo de SQL usa siempre la misma clase de Java:
// INT Integer, BIGINT Long, TEXT String, BOOL Boolean, DATE LocalDate, TIMESTAMP LocalDateTime, TIMESTAMPTZ Instant,
// DECIMAL BigDecimal, FLOAT Double, UUID UUID, JSON Json y BLOB Blob
public final class Tipos {

    // Un solo valor no debe poder llenar la memoria
    public static final int MAX_VALOR = 16 << 20;

    // Los dígitos de un DECIMAL. Caben en 16 bytes
    public static final int MAX_DIGITOS = 38;

    // Decimales de una división que no es exacta
    private static final int DECIMALES_DIVISION = 16;

    private static final Pattern MOMENTO = Pattern.compile(
            "(\\d{4}-\\d{2}-\\d{2})(?:[T ](\\d{2}:\\d{2}(?::\\d{2}(?:\\.\\d{1,9})?)?))?\\s*(\\S*)"
    );

    private static final DateTimeFormatter FECHA_HORA = new DateTimeFormatterBuilder()
            .appendPattern("uuuu-MM-dd HH:mm:ss").appendFraction(ChronoField.NANO_OF_SECOND, 0, 9, true).toFormatter();

    private static final DateTimeFormatter CON_ZONA = new DateTimeFormatterBuilder()
            .append(FECHA_HORA).appendOffset("+HH:MM", "+00:00").toFormatter();

    private Tipos() {
    }

    // null si el nombre no es de ningún tipo
    public static String porNombre(String nombre) {
        return switch (nombre) {
            case "INT", "INTEGER", "INT4", "INT2", "SMALLINT" -> "INT";
            case "BIGINT", "INT8" -> "BIGINT";
            case "DECIMAL", "NUMERIC" -> "DECIMAL";
            case "FLOAT", "DOUBLE", "REAL", "FLOAT8", "FLOAT4" -> "FLOAT";
            case "TEXT", "VARCHAR" -> "TEXT";
            case "BOOL", "BOOLEAN" -> "BOOL";
            case "DATE" -> "DATE";
            case "TIMESTAMP" -> "TIMESTAMP";
            case "TIMESTAMPTZ" -> "TIMESTAMPTZ";
            case "UUID" -> "UUID";
            case "JSON", "JSONB" -> "JSON";
            case "BLOB", "BYTEA" -> "BLOB";
            default -> null;
        };
    }

    // null si el valor es NULL
    public static String de(Object valor) {
        return switch (valor) {
            case null -> null;
            case Integer v -> "INT";
            case Long v -> "BIGINT";
            case BigDecimal v -> "DECIMAL";
            case Double v -> "FLOAT";
            case String v -> "TEXT";
            case Boolean v -> "BOOL";
            case LocalDate v -> "DATE";
            case LocalDateTime v -> "TIMESTAMP";
            case Instant v -> "TIMESTAMPTZ";
            case UUID v -> "UUID";
            case Json v -> "JSON";
            case Blob v -> "BLOB";
            default -> throw new IllegalStateException("Valor de tipo desconocido: " + valor.getClass());
        };
    }

    // DECIMAL(10,2) -> DECIMAL y VARCHAR(10) -> TEXT
    public static String base(String tipo) {
        return tipo == null ? null : tipo.startsWith("DECIMAL") ? "DECIMAL" : tipo.startsWith("VARCHAR") ? "TEXT" : tipo;
    }

    public static boolean esNumerico(String tipo) {
        return esEntero(tipo) || "DECIMAL".equals(tipo) || "FLOAT".equals(tipo);
    }

    public static boolean esEntero(String tipo) {
        return "INT".equals(tipo) || "BIGINT".equals(tipo);
    }

    // Tipo en el que se calcula o compara con dos numéricos; null es NULL y vale para cualquiera
    public static String comun(String a, String b) {
        return "FLOAT".equals(a) || "FLOAT".equals(b) ? "FLOAT"
                : "DECIMAL".equals(a) || "DECIMAL".equals(b) ? "DECIMAL"
                : "BIGINT".equals(a) || "BIGINT".equals(b) ? "BIGINT" : "INT";
    }

    // Un texto se puede guardar en cualquier columna que no sea INT, BIGINT ni FLOAT si tiene el formato correcto,
    // cualquier número en DECIMAL y FLOAT, un entero en INT y BIGINT si cabe, y un TIMESTAMPTZ en TIMESTAMP.
    // DECIMAL admite texto porque los conectores lo entregan así, para no perder exactitud
    public static Object asignar(Object valor, String tipo, ZoneId zona) {
        boolean convertible = esEntero(tipo) ? valor instanceof Integer || valor instanceof Long
                : esNumerico(base(tipo)) ? valor instanceof Number || valor instanceof String && base(tipo).equals("DECIMAL")
                : valor instanceof String || valor instanceof Instant && tipo.equals("TIMESTAMP");
        return convertible ? convertir(valor, tipo, zona) : valor;
    }

    // Dos valores iguales tienen siempre la misma: 1.0 y 1.00 no son iguales para Java
    public static Object llave(Object valor) {
        return valor instanceof BigDecimal numero ? numero.stripTrailingZeros() : valor;
    }

    // CAST. zona es la de la sesión, para lo que no indica ninguna
    public static Object convertir(Object valor, String tipo, ZoneId zona) {

        if (valor == null || de(valor).equals(tipo)) {
            return valor;
        }

        try {

            Object convertido = switch (base(tipo)) {

                case "TEXT" -> limitado(texto(valor, zona), tipo);

                case "INT" -> valor instanceof String t ? Integer.valueOf(t.strip())
                        : valor instanceof Boolean b ? (Object) (b ? 1 : 0)
                        : valor instanceof Json j ? (Object) Integer.valueOf(j.texto())
                        : valor instanceof Number n ? (Object) exacto(n).setScale(0, RoundingMode.HALF_UP).intValueExact()
                        : null;

                case "BIGINT" -> valor instanceof String t ? Long.valueOf(t.strip())
                        : valor instanceof Boolean b ? (Object) (b ? 1L : 0L)
                        : valor instanceof Json j ? (Object) Long.valueOf(j.texto())
                        : valor instanceof Number n ? (Object) exacto(n).setScale(0, RoundingMode.HALF_UP).longValueExact()
                        : null;

                case "DECIMAL" -> {
                    BigDecimal numero = exacto(valor);
                    yield numero == null ? null : decimal(numero, tipo);
                }

                case "FLOAT" -> {
                    BigDecimal numero = exacto(valor);
                    yield numero == null ? null : real(numero.doubleValue());
                }

                case "BOOL" -> switch (valor instanceof Json j ? j.texto() : valor.toString().strip().toLowerCase()) {
                    case "true", "t", "1" -> true;
                    case "false", "f", "0" -> false;
                    default -> null;
                };

                case "DATE" -> switch (valor) {
                    case String t -> {
                        LocalDateTime momento = fechaHora(t);
                        yield momento == null ? null : momento.toLocalDate();
                    }
                    case LocalDateTime t -> t.toLocalDate();
                    case Instant t -> LocalDate.ofInstant(t, zona);
                    default -> null;
                };

                case "TIMESTAMP" -> switch (valor) {
                    case String t -> fechaHora(t);
                    case LocalDate t -> t.atStartOfDay();
                    case Instant t -> LocalDateTime.ofInstant(t, zona);
                    default -> null;
                };

                case "TIMESTAMPTZ" -> switch (valor) {
                    case String t -> momento(t, zona);
                    case LocalDate t -> t.atStartOfDay(zona).toInstant();
                    case LocalDateTime t -> t.atZone(zona).toInstant();
                    default -> null;
                };

                case "UUID" -> valor instanceof String t && t.strip().length() == 36 ? UUID.fromString(t.strip()) : null;

                case "JSON" -> valor instanceof String t ? Json.leer(t) : null;

                default -> valor instanceof String t ? Blob.leer(t) : null;
            };

            if (convertido != null) {
                return convertido;
            }

        } catch (ArithmeticException | NumberFormatException | DateTimeException e) {
            // El mismo mensaje que si no tiene el formato
        }

        String original = String.valueOf(valor);

        throw new IllegalArgumentException("No se puede convertir a " + tipo + ": "
                + original.substring(0, Math.min(original.length(), 60)));
    }

    // No recorta: se perderían datos sin avisar. Cuenta letras, no bytes
    private static String limitado(String texto, String tipo) {

        if (!tipo.equals("TEXT")) {

            int maximo = Integer.parseInt(tipo.substring(tipo.indexOf('(') + 1, tipo.length() - 1));
            int longitud = texto.codePointCount(0, texto.length());

            if (longitud > maximo) {
                throw new IllegalArgumentException("El texto tiene " + longitud + " caracteres y " + tipo + " admite " + maximo);
            }
        }

        return texto;
    }

    // null si no es un número
    private static BigDecimal exacto(Object valor) {
        return switch (valor) {
            case BigDecimal v -> v;
            case Integer v -> BigDecimal.valueOf(v);
            case Long v -> BigDecimal.valueOf(v);
            case Double v -> BigDecimal.valueOf(v);
            // Leer un número de millones de cifras tardaría demasiado
            case String v when v.length() <= 400 -> new BigDecimal(v.strip());
            case Json v when v.texto().length() <= 400 -> new BigDecimal(v.texto());
            default -> null;
        };
    }

    // Ajusta un número a MAX_DIGITOS y, si el tipo los indica, a sus dígitos y decimales. Redondea los decimales
    // que sobran, pero nunca pierde la parte entera
    private static BigDecimal decimal(BigDecimal valor, String tipo) {

        // Antes de tocarlo: con 1e999999999 cualquier cálculo agotaría la memoria
        long enteros = (long) valor.precision() - valor.scale();
        BigDecimal numero = valor;

        if (valor.signum() == 0 || enteros < -MAX_DIGITOS) {
            numero = BigDecimal.valueOf(0, Math.clamp(valor.scale(), 0, MAX_DIGITOS));
        } else if (enteros <= MAX_DIGITOS) {
            numero = numero.setScale(Math.clamp(valor.scale(), 0, MAX_DIGITOS), RoundingMode.HALF_UP)
                    .round(new MathContext(MAX_DIGITOS, RoundingMode.HALF_UP));
            numero = numero.scale() < 0 ? numero.setScale(0) : numero;
        }

        int maximo = MAX_DIGITOS;

        if (tipo.endsWith(")") && (long) numero.precision() - numero.scale() <= MAX_DIGITOS) {
            String[] partes = tipo.substring(tipo.indexOf('(') + 1, tipo.length() - 1).split(",");
            numero = numero.setScale(Integer.parseInt(partes[1]), RoundingMode.HALF_UP);
            maximo = Integer.parseInt(partes[0]) - numero.scale();
        }

        if (numero.signum() != 0 && (long) numero.precision() - numero.scale() > maximo) {
            throw new IllegalArgumentException("Número fuera de rango para " + tipo);
        }

        return numero;
    }

    // Sin infinitos, NaN ni -0
    private static Double real(double valor) {

        if (!Double.isFinite(valor)) {
            throw new IllegalArgumentException("Número fuera de rango para FLOAT");
        }

        return valor + 0.0;
    }

    // Al menos uno de los dos es DECIMAL o FLOAT
    public static Object operar(String operador, Number a, Number b) {

        if (a instanceof Double || b instanceof Double) {

            double x = a.doubleValue();
            double y = b.doubleValue();

            if (operador.equals("/") && y == 0) {
                throw new IllegalArgumentException("División entre cero");
            }

            return real(switch (operador) {
                case "+" -> x + y;
                case "-" -> x - y;
                case "*" -> x * y;
                default -> x / y;
            });
        }

        BigDecimal x = exacto(a);
        BigDecimal y = exacto(b);

        return decimal(switch (operador) {
            case "+" -> x.add(y);
            case "-" -> x.subtract(y);
            case "*" -> x.multiply(y);
            default -> dividir(x, y);
        }, "DECIMAL");
    }

    private static BigDecimal dividir(BigDecimal a, BigDecimal b) {

        if (b.signum() == 0) {
            throw new IllegalArgumentException("División entre cero");
        }

        int decimales = Math.max(a.scale(), b.scale());
        BigDecimal resultado = a.divide(b, Math.max(decimales, DECIMALES_DIVISION), RoundingMode.HALF_UP)
                .stripTrailingZeros();

        return resultado.scale() < decimales ? resultado.setScale(decimales) : resultado;
    }

    // Una zona que no se va a usar es un error: mejor no perderla en silencio
    private static LocalDateTime fechaHora(String texto) {
        Matcher partes = MOMENTO.matcher(texto.strip());
        return partes.matches() && partes.group(3).isEmpty() ? local(partes) : null;
    }

    private static Instant momento(String texto, ZoneId zona) {

        Matcher partes = MOMENTO.matcher(texto.strip());

        return !partes.matches() ? null
                : local(partes).atZone(partes.group(3).isEmpty() ? zona : ZoneId.of(partes.group(3))).toInstant();
    }

    private static LocalDateTime local(Matcher partes) {
        return LocalDate.parse(partes.group(1))
                .atTime(partes.group(2) == null ? LocalTime.MIDNIGHT : LocalTime.parse(partes.group(2)));
    }

    public static ZoneId zona(String nombre) {
        try {
            return ZoneId.of(nombre);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException("Zona horaria no válida: " + nombre + ". Ejemplo: America/Mexico_City");
        }
    }

    public static String texto(Object valor, ZoneId zona) {
        return switch (valor) {
            case Instant t -> CON_ZONA.format(t.atZone(zona));
            case LocalDateTime t -> FECHA_HORA.format(t);
            case BigDecimal v -> v.toPlainString();
            default -> valor.toString();
        };
    }

    // Ambos valores son del mismo tipo, o los dos números, y no nulos
    public static int comparar(Object a, Object b) {

        if (a instanceof Number x && b instanceof Number y && a.getClass() != b.getClass()) {
            return a instanceof Double || b instanceof Double
                    ? Double.compare(x.doubleValue(), y.doubleValue())
                    : exacto(a).compareTo(exacto(b));
        }

        return switch (a) {
            case Integer v -> v.compareTo((Integer) b);
            case Long v -> v.compareTo((Long) b);
            case BigDecimal v -> v.compareTo((BigDecimal) b);
            case Double v -> v.compareTo((Double) b);
            case String v -> v.compareTo((String) b);
            case Boolean v -> v.compareTo((Boolean) b);
            case LocalDate v -> v.compareTo((LocalDate) b);
            case LocalDateTime v -> v.compareTo((LocalDateTime) b);
            case Instant v -> v.compareTo((Instant) b);
            case Json v -> v.texto().compareTo(((Json) b).texto());
            case Blob v -> v.compareTo((Blob) b);
            case UUID v -> {
                // El orden de Java trata cada mitad como un número con signo
                UUID otro = (UUID) b;
                int c = Long.compareUnsigned(v.getMostSignificantBits(), otro.getMostSignificantBits());
                yield c != 0 ? c : Long.compareUnsigned(v.getLeastSignificantBits(), otro.getLeastSignificantBits());
            }
            default -> throw new IllegalStateException();
        };
    }

    // Los que pueden ser largos: se guardan con su longitud, y en otras páginas si no caben
    static boolean esVariable(String tipo) {
        return tipo.equals("TEXT") || tipo.equals("JSON") || tipo.equals("BLOB");
    }

    static byte[] bytes(Object valor) {

        byte[] bytes = switch (valor) {
            case Integer v -> ByteBuffer.allocate(4).putInt(v).array();
            case Long v -> ByteBuffer.allocate(8).putLong(v).array();
            case Double v -> ByteBuffer.allocate(8).putDouble(v).array();
            // Decimales (1) y el número sin la coma (16)
            case BigDecimal v -> {
                byte[] numero = v.unscaledValue().toByteArray();
                byte[] salida = new byte[17];
                Arrays.fill(salida, (byte) (v.signum() < 0 ? 0xFF : 0));
                salida[0] = (byte) v.scale();
                System.arraycopy(numero, 0, salida, 17 - numero.length, numero.length);
                yield salida;
            }
            case String v -> v.getBytes(StandardCharsets.UTF_8);
            case Boolean v -> new byte[]{(byte) (v ? 1 : 0)};
            case LocalDate v -> ByteBuffer.allocate(8).putLong(v.toEpochDay()).array();
            case LocalDateTime v -> segundos(v.toEpochSecond(ZoneOffset.UTC), v.getNano());
            case Instant v -> segundos(v.getEpochSecond(), v.getNano());
            case UUID v -> ByteBuffer.allocate(16)
                    .putLong(v.getMostSignificantBits()).putLong(v.getLeastSignificantBits()).array();
            case Json v -> v.texto().getBytes(StandardCharsets.UTF_8);
            case Blob v -> v.getBytes();
            default -> throw new IllegalStateException();
        };

        if (bytes.length > MAX_VALOR) {
            throw new IllegalArgumentException("Un valor ocupa " + bytes.length + " bytes y el máximo es " + MAX_VALOR);
        }

        return bytes;
    }

    private static byte[] segundos(long segundos, int nanos) {
        return ByteBuffer.allocate(12).putLong(segundos).putInt(nanos).array();
    }

    // Lo que ocupa si no es variable
    static int tamano(String tipo) {
        return switch (tipo) {
            case "INT" -> 4;
            case "BOOL" -> 1;
            case "BIGINT", "DATE", "FLOAT" -> 8;
            case "DECIMAL" -> 17;
            case "UUID" -> 16;
            default -> 12;
        };
    }

    static Object leer(byte[] bytes, String tipo) {

        ByteBuffer entrada = ByteBuffer.wrap(bytes);

        return switch (tipo) {
            case "INT" -> entrada.getInt();
            case "BIGINT" -> entrada.getLong();
            case "FLOAT" -> entrada.getDouble();
            case "DECIMAL" -> new BigDecimal(new BigInteger(bytes, 1, 16), bytes[0]);
            case "TEXT" -> new String(bytes, StandardCharsets.UTF_8);
            case "BOOL" -> bytes[0] == 1;
            case "DATE" -> LocalDate.ofEpochDay(entrada.getLong());
            case "TIMESTAMP" -> LocalDateTime.ofEpochSecond(entrada.getLong(), entrada.getInt(), ZoneOffset.UTC);
            case "TIMESTAMPTZ" -> Instant.ofEpochSecond(entrada.getLong(), entrada.getInt());
            case "UUID" -> new UUID(entrada.getLong(), entrada.getLong());
            case "JSON" -> new Json(new String(bytes, StandardCharsets.UTF_8));
            case "BLOB" -> new Blob(bytes);
            default -> throw new IllegalStateException("Tipo desconocido: " + tipo);
        };
    }

    // =====================================
    // CLAVES DE ÍNDICE
    // =====================================

    // Como límite de un rango: lo que empieza por este texto
    public record Prefijo(String texto) {
    }

    // Escribe bytes que se ordenan igual que comparar, con NULL primero. De un valor largo solo se guardan
    // los primeros maximo bytes y un resumen: sirve para buscarlo exacto. Con esCota se omite el resumen, y
    // así todo lo que empieza igual queda dentro del rango
    static void escribirClave(ByteArrayOutputStream salida, Object valor, int maximo, boolean esCota) {

        if (valor == null) {
            salida.write(0);
            return;
        }

        salida.write(1);

        // Sin el 0 que marca el final, y todo lo que empieza igual queda dentro del rango
        if (valor instanceof Prefijo prefijo) {

            ByteArrayOutputStream inicio = new ByteArrayOutputStream();

            for (int i = 0; i < prefijo.texto().length() && inicio.size() <= maximo; i++) {
                escribirUnidad(inicio, prefijo.texto().charAt(i));
            }

            salida.write(inicio.toByteArray(), 0, Math.min(inicio.size(), maximo));
            return;
        }

        if (valor instanceof BigDecimal numero) {
            escribirDecimal(salida, numero.stripTrailingZeros());
            return;
        }

        if (valor instanceof Double numero) {
            long bits = Double.doubleToLongBits(numero);
            // Los negativos se ordenan al revés
            salida.writeBytes(ByteBuffer.allocate(8).putLong(bits < 0 ? ~bits : bits ^ Long.MIN_VALUE).array());
            return;
        }

        if (!(valor instanceof String) && !(valor instanceof Blob)) {
            byte[] bytes = bytes(valor);
            // El signo al revés: los negativos van antes
            if (!(valor instanceof UUID)) {
                bytes[0] ^= (byte) 0x80;
            }
            salida.writeBytes(bytes);
            return;
        }

        ByteArrayOutputStream contenido = new ByteArrayOutputStream();

        if (valor instanceof String texto) {
            for (int i = 0; i < texto.length() && contenido.size() <= maximo; i++) {
                escribirUnidad(contenido, texto.charAt(i));
            }
        } else {
            byte[] bytes = ((Blob) valor).getBytes();
            for (int i = 0; i < bytes.length && contenido.size() <= maximo; i++) {
                escribirEscapado(contenido, bytes[i] & 0xFF);
            }
        }

        if (contenido.size() <= maximo) {
            salida.writeBytes(contenido.toByteArray());
            salida.write(0);
            return;
        }

        salida.write(contenido.toByteArray(), 0, maximo);

        if (!esCota) {
            salida.write(0xFF);
            salida.writeBytes(resumir(bytes(valor)));
        }
    }

    // Signo, cuántas cifras enteras tiene, las cifras y un 0 al final. Los negativos, con todo al revés
    private static void escribirDecimal(ByteArrayOutputStream salida, BigDecimal numero) {

        salida.write(2 + numero.signum());

        if (numero.signum() == 0) {
            return;
        }

        byte[] cifras = numero.unscaledValue().abs().toString().getBytes(StandardCharsets.US_ASCII);
        byte[] clave = ByteBuffer.allocate(5 + cifras.length)
                .putInt(numero.precision() - numero.scale() ^ Integer.MIN_VALUE).put(cifras).array();

        for (byte b : clave) {
            salida.write(numero.signum() > 0 ? b : ~b);
        }
    }

    // Cada char por separado, como String.compareTo; el UTF-8 normal ordena distinto los emojis
    private static void escribirUnidad(ByteArrayOutputStream salida, char c) {
        if (c < 0x80) {
            escribirEscapado(salida, c);
        } else if (c < 0x800) {
            salida.write(0xC0 | c >> 6);
            salida.write(0x80 | c & 0x3F);
        } else {
            salida.write(0xE0 | c >> 12);
            salida.write(0x80 | c >> 6 & 0x3F);
            salida.write(0x80 | c & 0x3F);
        }
    }

    // El 0 marca el final y el 0xFF un valor cortado: no pueden aparecer dentro
    private static void escribirEscapado(ByteArrayOutputStream salida, int b) {
        if (b <= 1) {
            salida.write(1);
            salida.write(1 + b);
        } else if (b >= 0xFE) {
            salida.write(0xFE);
            salida.write(b);
        } else {
            salida.write(b);
        }
    }

    private static byte[] resumir(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static int maximoClave(int columnas) {
        return Math.max(16, 600 / columnas);
    }
}
