package com.gerasql.interprete;

import com.gerasql.storage.Blob;
import com.gerasql.storage.Tipos;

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
import java.util.UUID;

// Funciones del sistema. Con un argumento NULL devuelven NULL
public final class Funciones {

    // Nombre -> tipos de sus argumentos (| separa los que valen) y, al final, el que devuelve
    private static final Map<String, List<String>> FIRMAS = Map.ofEntries(
            Map.entry("NOW", List.of("TIMESTAMPTZ")),
            Map.entry("CURRENT_TIMESTAMP", List.of("TIMESTAMPTZ")),
            Map.entry("CURRENT_DATE", List.of("DATE")),
            Map.entry("GEN_RANDOM_UUID", List.of("UUID")),
            // La calcula Interprete
            Map.entry("NEXTVAL", List.of("TEXT", "INT")),

            // ENCRYPT necesita la clave pública y DECRYPT la privada
            Map.entry("GEN_KEY_PAIR", List.of("JSON")),
            Map.entry("ENCRYPT", List.of("TEXT", "TEXT", "BLOB")),
            Map.entry("DECRYPT", List.of("BLOB", "TEXT", "TEXT")),
            Map.entry("UPPER", List.of("TEXT", "TEXT")),
            Map.entry("LOWER", List.of("TEXT", "TEXT")),
            Map.entry("UNACCENT", List.of("TEXT", "TEXT")),
            Map.entry("LENGTH", List.of("TEXT|BLOB", "INT")),
            // Las escribe el analizador: con espacios nadie puede crear otra igual
            Map.entry("AT TIME ZONE", List.of("TIMESTAMP|TIMESTAMPTZ", "TEXT", "")),
            Map.entry("ORDER COLLATE", List.of("TEXT", "TEXT", "BLOB"))
    );

    private Funciones() {
    }

    static boolean existe(String nombre) {
        return FIRMAS.containsKey(nombre.toUpperCase(Locale.ROOT));
    }

    // tipos: los de los argumentos, null si no se conoce. Devuelve el del resultado
    static String comprobar(String nombre, List<String> tipos) {

        List<String> firma = FIRMAS.get(nombre.toUpperCase(Locale.ROOT));

        if (tipos.size() != firma.size() - 1) {
            throw new IllegalArgumentException(nombre + " necesita " + (firma.size() - 1) + " argumentos");
        }

        for (int k = 0; k < tipos.size(); k++) {
            if (tipos.get(k) != null && !List.of(firma.get(k).split("\\|")).contains(tipos.get(k))) {
                throw new IllegalArgumentException(nombre + " necesita " + firma.get(k) + " y se encontró " + tipos.get(k));
            }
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
