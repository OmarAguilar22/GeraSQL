package com.gerasql.interprete;

import com.gerasql.storage.Blob;
import com.gerasql.storage.Tipos;

import java.math.BigDecimal;
import java.text.Collator;
import java.text.Normalizer;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.IllformedLocaleException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

// Funciones del sistema. Con un argumento NULL devuelven NULL
public final class Funciones {

    // Nombre -> tipos de sus argumentos (| separa los que valen, ? es que se puede omitir) y, al final, el que devuelve
    private static final Map<String, List<String>> FIRMAS = Map.ofEntries(
            Map.entry("NOW", List.of("TIMESTAMPTZ")),
            Map.entry("CURRENT_TIMESTAMP", List.of("TIMESTAMPTZ")),
            Map.entry("CURRENT_DATE", List.of("DATE")),
            Map.entry("GEN_RANDOM_UUID", List.of("UUID")),
            // La calcula Interprete
            Map.entry("NEXTVAL", List.of("TEXT", "BIGINT")),

            // ENCRYPT necesita la clave pública y DECRYPT la privada
            Map.entry("GEN_KEY_PAIR", List.of("JSON")),
            Map.entry("ENCRYPT", List.of("TEXT", "TEXT", "BLOB")),
            Map.entry("DECRYPT", List.of("BLOB", "TEXT", "TEXT")),
            Map.entry("UPPER", List.of("TEXT", "TEXT")),
            Map.entry("LOWER", List.of("TEXT", "TEXT")),
            Map.entry("UNACCENT", List.of("TEXT", "TEXT")),
            Map.entry("LENGTH", List.of("TEXT|BLOB", "INT")),
            // COALESCE y NULLIF las calcula Interprete, que no les exige un tipo
            Map.entry("COALESCE", List.of("")),
            Map.entry("NULLIF", List.of("")),
            Map.entry("ABS", List.of("INT|BIGINT|DECIMAL|FLOAT", "")),
            Map.entry("MOD", List.of("INT|BIGINT", "INT|BIGINT", "")),
            Map.entry("TRIM", List.of("TEXT", "TEXT")),
            Map.entry("LTRIM", List.of("TEXT", "TEXT")),
            Map.entry("RTRIM", List.of("TEXT", "TEXT")),
            Map.entry("SUBSTRING", List.of("TEXT", "INT", "INT?", "TEXT")),
            Map.entry("LOCATE", List.of("TEXT", "TEXT", "INT?", "INT")),
            // Las preguntan los programas hechos para PostgreSQL
            Map.entry("VERSION", List.of("TEXT")),
            Map.entry("CURRENT_DATABASE", List.of("TEXT")),
            Map.entry("CURRENT_SCHEMA", List.of("TEXT")),
            Map.entry("TO_CHAR", List.of("DATE|TIMESTAMP|TIMESTAMPTZ|INT|BIGINT|DECIMAL|FLOAT", "TEXT", "TEXT")),
            Map.entry("DATE_TRUNC", List.of("TEXT", "DATE|TIMESTAMP|TIMESTAMPTZ", "TIMESTAMP")),
            // Los candados los lleva la sesión
            Map.entry("PG_ADVISORY_LOCK", List.of("INT|BIGINT", "TEXT")),
            Map.entry("PG_ADVISORY_XACT_LOCK", List.of("INT|BIGINT", "TEXT")),
            Map.entry("PG_TRY_ADVISORY_LOCK", List.of("INT|BIGINT", "BOOL")),
            Map.entry("PG_TRY_ADVISORY_XACT_LOCK", List.of("INT|BIGINT", "BOOL")),
            Map.entry("PG_ADVISORY_UNLOCK", List.of("INT|BIGINT", "BOOL")),
            // Las escribe el analizador: con espacios nadie puede crear otra igual
            Map.entry("AT TIME ZONE", List.of("TIMESTAMP|TIMESTAMPTZ", "TEXT", "")),
            Map.entry("ORDER COLLATE", List.of("TEXT", "TEXT", "BLOB")),
            Map.entry("LIKE ESCAPE", List.of("TEXT", "TEXT", "TEXT"))
    );

    // Las que pueden coincidir con una función que el usuario ya tuviera
    static final Set<String> NUEVAS = Set.of(
            "COALESCE", "NULLIF", "ABS", "MOD", "TRIM", "LTRIM", "RTRIM", "SUBSTRING", "LOCATE",
            "TO_CHAR", "DATE_TRUNC", "VERSION", "CURRENT_DATABASE", "CURRENT_SCHEMA"
    );

    private Funciones() {
    }

    // El de un parámetro $1 en esa posición; null si puede ser un texto
    static String tipoArgumento(String nombre, int k) {
        List<String> firma = FIRMAS.get(nombre.toUpperCase(Locale.ROOT));
        List<String> tipos = k < firma.size() - 1 ? List.of(firma.get(k).split("[|?]")) : List.of("TEXT");
        return tipos.contains("TEXT") ? null : tipos.get(0);
    }

    // No se puede calcular más veces de las que pide la consulta
    static boolean tieneEfectos(String nombre) {
        return nombre.equalsIgnoreCase("NEXTVAL") || nombre.toUpperCase(Locale.ROOT).startsWith("PG_");
    }

    static boolean existe(String nombre) {
        return FIRMAS.containsKey(nombre.toUpperCase(Locale.ROOT));
    }

    // tipos: los de los argumentos, null si no se conoce. Devuelve el del resultado
    static String comprobar(String nombre, List<String> tipos) {

        List<String> firma = FIRMAS.get(nombre.toUpperCase(Locale.ROOT));

        int maximo = firma.size() - 1;
        int minimo = maximo - (int) firma.stream().filter(t -> t.endsWith("?")).count();

        if (tipos.size() < minimo || tipos.size() > maximo) {
            throw new IllegalArgumentException(nombre + " necesita " + (minimo == maximo ? "" : minimo + " o ") + maximo + " argumentos");
        }

        for (int k = 0; k < tipos.size(); k++) {
            if (tipos.get(k) != null && !List.of(firma.get(k).split("[|?]")).contains(tipos.get(k))) {
                throw new IllegalArgumentException(nombre + " necesita " + firma.get(k) + " y se encontró " + tipos.get(k));
            }
        }

        if (nombre.equalsIgnoreCase("ABS")) {
            return tipos.get(0);
        }

        if (nombre.equalsIgnoreCase("MOD")) {
            return Tipos.comun(tipos.get(0), tipos.get(1));
        }

        if (nombre.equalsIgnoreCase("DATE_TRUNC") && "TIMESTAMPTZ".equals(tipos.get(1))) {
            return "TIMESTAMPTZ";
        }

        // Pasa de hora local a momento y al revés
        return nombre.equals("AT TIME ZONE")
                ? "TIMESTAMPTZ".equals(tipos.get(0)) ? "TIMESTAMP" : "TIMESTAMPTZ"
                : firma.get(firma.size() - 1);
    }

    // ahora es el mismo durante toda la instrucción
    static Object llamar(String nombre, List<Object> a, ZoneId zona, Instant ahora) {

        if (a.contains(null)) {
            return null;
        }

        return switch (nombre.toUpperCase(Locale.ROOT)) {
            case "NOW", "CURRENT_TIMESTAMP" -> ahora;
            case "CURRENT_DATE" -> LocalDate.ofInstant(ahora, zona);
            case "GEN_RANDOM_UUID" -> UUID.randomUUID();
            case "GEN_KEY_PAIR" -> Tipos.convertir(CurvaEliptica.generarPar(), "JSON", zona);
            case "ENCRYPT" -> CurvaEliptica.cifrar((String) a.get(0), (String) a.get(1));
            case "DECRYPT" -> CurvaEliptica.descifrar((Blob) a.get(0), (String) a.get(1));
            case "UPPER" -> ((String) a.get(0)).toUpperCase(Locale.ROOT);
            case "LOWER" -> ((String) a.get(0)).toLowerCase(Locale.ROOT);
            // Separa cada letra de su acento y quita los acentos
            case "UNACCENT" -> Normalizer.normalize((String) a.get(0), Normalizer.Form.NFD).replaceAll("\\p{Mn}+", "");
            case "LENGTH" -> a.get(0) instanceof Blob blob ? blob.longitud()
                    : ((String) a.get(0)).codePointCount(0, ((String) a.get(0)).length());
            case "ABS" -> switch (a.get(0)) {
                case Integer n when n == Integer.MIN_VALUE ->
                        throw new IllegalArgumentException("Resultado fuera de rango para INT: ABS(" + n + ")");
                case Integer n -> Math.abs(n);
                case Long n when n == Long.MIN_VALUE ->
                        throw new IllegalArgumentException("Resultado fuera de rango para BIGINT: ABS(" + n + ")");
                case Long n -> Math.abs(n);
                case Double n -> Math.abs(n);
                default -> ((BigDecimal) a.get(0)).abs();
            };
            case "MOD" -> {
                long divisor = ((Number) a.get(1)).longValue();
                if (divisor == 0) {
                    throw new IllegalArgumentException("División entre cero");
                }
                long resto = ((Number) a.get(0)).longValue() % divisor;
                yield a.get(0) instanceof Long || a.get(1) instanceof Long ? (Object) resto : (Object) (int) resto;
            }
            case "VERSION" -> "PostgreSQL 15.0 (GeraSQL)";
            case "CURRENT_DATABASE" -> "gerasql";
            case "CURRENT_SCHEMA" -> "public";
            case "TO_CHAR" -> Formatos.texto(a.get(0), (String) a.get(1), zona);
            case "DATE_TRUNC" -> Formatos.truncar((String) a.get(0), a.get(1), zona);
            case "TRIM" -> recortar((String) a.get(0), true, true);
            case "LTRIM" -> recortar((String) a.get(0), true, false);
            case "RTRIM" -> recortar((String) a.get(0), false, true);
            // La primera letra es la 1
            case "SUBSTRING" -> {
                int[] letras = ((String) a.get(0)).codePoints().toArray();
                long cuantas = a.size() < 3 ? Integer.MAX_VALUE : (Integer) a.get(2);
                if (cuantas < 0) {
                    throw new IllegalArgumentException("SUBSTRING no admite una longitud negativa");
                }
                int desde = Math.min(Math.max((Integer) a.get(1) - 1, 0), letras.length);
                long hasta = Math.min((Integer) a.get(1) - 1L + cuantas, letras.length);
                yield new String(letras, desde, (int) Math.max(hasta - desde, 0));
            }
            // Posición de un texto dentro de otro; 0 si no está
            case "LOCATE" -> {
                String texto = (String) a.get(1);
                int letras = texto.codePointCount(0, texto.length());
                int desde = a.size() < 3 ? 1 : Math.max((Integer) a.get(2), 1);
                int lugar = desde > letras + 1 ? -1
                        : texto.indexOf((String) a.get(0), texto.offsetByCodePoints(0, desde - 1));
                yield lugar < 0 ? 0 : texto.codePointCount(0, lugar) + 1;
            }
            // LIKE usa \ para que % y _ sean letras: cambia el carácter pedido por ese
            case "LIKE ESCAPE" -> {
                String escape = (String) a.get(1);
                if (escape.codePointCount(0, escape.length()) > 1) {
                    throw new IllegalArgumentException("ESCAPE necesita un solo carácter");
                }
                StringBuilder patron = new StringBuilder();
                int[] letras = ((String) a.get(0)).codePoints().toArray();
                for (int i = 0; i < letras.length; i++) {
                    boolean literal = !escape.isEmpty() && letras[i] == escape.codePointAt(0);
                    if (literal && ++i == letras.length) {
                        throw new IllegalArgumentException("El patrón de LIKE no puede acabar en el carácter de ESCAPE");
                    }
                    patron.append(literal || letras[i] == '\\' ? "\\" : "").appendCodePoint(letras[i]);
                }
                yield patron.toString();
            }
            case "AT TIME ZONE" -> {
                ZoneId otra = Tipos.zona((String) a.get(1));
                yield a.get(0) instanceof Instant momento
                        ? LocalDateTime.ofInstant(momento, otra)
                        : ((LocalDateTime) a.get(0)).atZone(otra).toInstant();
            }
            case "ORDER COLLATE" -> new Blob(
                    ordenador((String) a.get(1)).getCollationKey((String) a.get(0)).toByteArray()
            );
            default -> throw new IllegalStateException(nombre);
        };
    }

    // Quita los espacios de los extremos
    private static String recortar(String texto, boolean izquierda, boolean derecha) {

        int inicio = 0;
        int fin = texto.length();

        while (izquierda && inicio < fin && texto.charAt(inicio) == ' ') {
            inicio++;
        }

        while (derecha && fin > inicio && texto.charAt(fin - 1) == ' ') {
            fin--;
        }

        return texto.substring(inicio, fin);
    }

    // Reglas de ordenación de un idioma: en español, la ñ va después de la n y los acentos no cuentan
    private static Collator ordenador(String idioma) {
        try {

            Locale locale = new Locale.Builder().setLanguageTag(idioma).build();

            if (!locale.getLanguage().isEmpty()) {
                return Collator.getInstance(locale);
            }

        } catch (IllformedLocaleException e) {
            // El mismo mensaje que si está vacío
        }

        throw new IllegalArgumentException("Idioma no válido: " + idioma + ". Ejemplo: es, fr, de-AT");
    }
}
