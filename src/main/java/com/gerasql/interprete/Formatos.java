package com.gerasql.interprete;

import com.gerasql.storage.Tipos;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.time.temporal.IsoFields;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

// TO_CHAR y DATE_TRUNC, con los patrones de PostgreSQL. Los nombres de meses y días van en inglés, como allí
final class Formatos {

    private record Campo(String patron, Function<ZonedDateTime, String> valor) {
    }

    private static final String[] MESES = {"January", "February", "March", "April", "May", "June", "July", "August",
            "September", "October", "November", "December"};
    private static final String[] DIAS = {"Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday", "Sunday"};

    // Los más largos antes: YYYY no es YY dos veces
    private static final List<Campo> CAMPOS = List.of(
            new Campo("YYYY", f -> cifras(f.getYear(), 4)),
            new Campo("IYYY", f -> cifras(f.get(IsoFields.WEEK_BASED_YEAR), 4)),
            new Campo("YY", f -> cifras(f.getYear() % 100, 2)),
            new Campo("MONTH", f -> nueve(mes(f).toUpperCase(Locale.ROOT))),
            new Campo("Month", f -> nueve(mes(f))),
            new Campo("month", f -> nueve(mes(f).toLowerCase(Locale.ROOT))),
            new Campo("MON", f -> mes(f).substring(0, 3).toUpperCase(Locale.ROOT)),
            new Campo("Mon", f -> mes(f).substring(0, 3)),
            new Campo("mon", f -> mes(f).substring(0, 3).toLowerCase(Locale.ROOT)),
            new Campo("MM", f -> cifras(f.getMonthValue(), 2)),
            new Campo("MI", f -> cifras(f.getMinute(), 2)),
            new Campo("MS", f -> cifras(f.getNano() / 1_000_000, 3)),
            new Campo("DAY", f -> nueve(dia(f).toUpperCase(Locale.ROOT))),
            new Campo("Day", f -> nueve(dia(f))),
            new Campo("day", f -> nueve(dia(f).toLowerCase(Locale.ROOT))),
            new Campo("DDD", f -> cifras(f.getDayOfYear(), 3)),
            new Campo("DD", f -> cifras(f.getDayOfMonth(), 2)),
            new Campo("DY", f -> dia(f).substring(0, 3).toUpperCase(Locale.ROOT)),
            new Campo("Dy", f -> dia(f).substring(0, 3)),
            new Campo("dy", f -> dia(f).substring(0, 3).toLowerCase(Locale.ROOT)),
            new Campo("D", f -> cifras(f.getDayOfWeek().getValue() % 7 + 1, 1)),
            new Campo("HH24", f -> cifras(f.getHour(), 2)),
            new Campo("HH12", f -> cifras((f.getHour() + 11) % 12 + 1, 2)),
            new Campo("HH", f -> cifras((f.getHour() + 11) % 12 + 1, 2)),
            new Campo("SS", f -> cifras(f.getSecond(), 2)),
            new Campo("US", f -> cifras(f.getNano() / 1000, 6)),
            new Campo("AM", f -> f.getHour() < 12 ? "AM" : "PM"),
            new Campo("PM", f -> f.getHour() < 12 ? "AM" : "PM"),
            new Campo("am", f -> f.getHour() < 12 ? "am" : "pm"),
            new Campo("pm", f -> f.getHour() < 12 ? "am" : "pm"),
            new Campo("IW", f -> cifras(f.get(IsoFields.WEEK_OF_WEEK_BASED_YEAR), 2)),
            new Campo("WW", f -> cifras((f.getDayOfYear() - 1) / 7 + 1, 2)),
            new Campo("Q", f -> cifras(f.get(IsoFields.QUARTER_OF_YEAR), 1))
    );

    private Formatos() {
    }

    private static String cifras(int numero, int cuantas) {
        return String.format(Locale.ROOT, "%0" + cuantas + "d", numero);
    }

    private static String mes(ZonedDateTime f) {
        return MESES[f.getMonthValue() - 1];
    }

    private static String dia(ZonedDateTime f) {
        return DIAS[f.getDayOfWeek().getValue() - 1];
    }

    // Sin FM, los nombres ocupan 9 letras
    private static String nueve(String nombre) {
        return String.format("%-9s", nombre);
    }

    private static ZonedDateTime momento(Object valor, ZoneId zona) {
        return switch (valor) {
            case Instant i -> i.atZone(zona);
            case LocalDateTime t -> t.atZone(zona);
            default -> ((LocalDate) valor).atStartOfDay(zona);
        };
    }

    static String texto(Object valor, String patron, ZoneId zona) {

        if (valor instanceof Number) {
            return numero((BigDecimal) Tipos.convertir(valor, "DECIMAL", zona), patron);
        }

        // Una hora local se muestra tal cual, aunque en esa zona no exista por el cambio de horario
        ZonedDateTime fecha = valor instanceof LocalDateTime t ? t.atZone(java.time.ZoneOffset.UTC) : momento(valor, zona);
        StringBuilder texto = new StringBuilder();
        boolean sinRelleno = false;
        int i = 0;

        while (i < patron.length()) {

            if (patron.charAt(i) == '"') {
                int fin = patron.indexOf('"', i + 1);
                fin = fin < 0 ? patron.length() : fin;
                texto.append(patron, i + 1, fin);
                i = fin + 1;
                continue;
            }

            if (patron.startsWith("FM", i)) {
                sinRelleno = true;
                i += 2;
                continue;
            }

            Campo campo = null;

            // Los números valen en mayúsculas o minúsculas; los nombres, como se escriban
            for (Campo posible : CAMPOS) {
                if (patron.startsWith(posible.patron(), i) || !esNombre(posible.patron())
                        && patron.regionMatches(true, i, posible.patron(), 0, posible.patron().length())) {
                    campo = posible;
                    break;
                }
            }

            if (campo == null) {
                texto.append(patron.charAt(i++));
                continue;
            }

            String parte = campo.valor().apply(fecha);
            texto.append(sinRelleno ? parte.strip().replaceFirst("^0+(?=\\d)", "") : parte);
            sinRelleno = false;
            i += campo.patron().length();
        }

        return texto.toString();
    }

    private static boolean esNombre(String patron) {
        return patron.toUpperCase(Locale.ROOT).matches("MON(TH)?|DAY|DY|[AP]M");
    }

    // 9 es una cifra, o un espacio si sobra; 0, una cifra siempre. También , . $ y FM
    private static String numero(BigDecimal valor, String patron) {

        boolean sinRelleno = patron.startsWith("FM");
        String formato = (sinRelleno ? patron.substring(2) : patron).replace('G', ',').replace('D', '.');

        if (!formato.matches("[90,.$]*") || formato.indexOf('.') != formato.lastIndexOf('.')) {
            throw new IllegalArgumentException("Patrón de número no válido en TO_CHAR: " + patron + ". Admite 9 0 , . $ y FM");
        }

        int punto = formato.indexOf('.');
        String entera = punto < 0 ? formato : formato.substring(0, punto);
        String decimal = punto < 0 ? "" : formato.substring(punto + 1).replaceAll("[^90]", "");

        BigDecimal redondeado = valor.setScale(decimal.length(), RoundingMode.HALF_UP);
        String[] partes = redondeado.abs().toPlainString().split("\\.");
        String cifras = partes[0].equals("0") ? "" : partes[0];
        int huecos = entera.replaceAll("[^90]", "").length();
        boolean cabe = cifras.length() <= huecos;
        int primerCero = entera.indexOf('0');

        StringBuilder alReves = new StringBuilder();
        int quedan = cifras.length();

        for (int i = entera.length() - 1; i >= 0; i--) {

            char c = entera.charAt(i);
            boolean hayMas = quedan > 0 || primerCero >= 0 && primerCero < i;

            if (c == ',') {
                alReves.append(hayMas ? "," : sinRelleno ? "" : " ");
            } else if (c != '$') {
                alReves.append(!cabe ? "#" : quedan > 0 ? String.valueOf(cifras.charAt(--quedan))
                        : primerCero >= 0 && primerCero <= i || punto < 0 && cifras.isEmpty() && alReves.isEmpty()
                        ? "0" : sinRelleno ? "" : " ");
            }
        }

        String izquierda = alReves.reverse().toString();
        String derecha = punto < 0 ? "" : "." + (cabe ? partes.length > 1 ? partes[1] : "" : "#".repeat(decimal.length()));

        // Los 9 finales no se muestran con FM si son ceros
        if (sinRelleno && cabe && !derecha.isEmpty()) {
            int minimo = decimal.lastIndexOf('0') + 2;
            while (derecha.length() > minimo && derecha.endsWith("0")) {
                derecha = derecha.substring(0, derecha.length() - 1);
            }
        }

        // El signo y la moneda van pegados a la primera cifra
        String cuerpo = izquierda.stripLeading();
        String delante = (redondeado.signum() < 0 ? "-" : sinRelleno ? "" : " ") + (formato.contains("$") ? "$" : "");

        return (sinRelleno ? "" : " ".repeat(izquierda.length() - cuerpo.length())) + delante + cuerpo + derecha;
    }

    // Un DATE da un TIMESTAMP
    static Object truncar(String campo, Object valor, ZoneId zona) {

        LocalDateTime local = switch (valor) {
            case Instant i -> LocalDateTime.ofInstant(i, zona);
            case LocalDateTime t -> t;
            default -> ((LocalDate) valor).atStartOfDay();
        };

        LocalDate dia = local.toLocalDate();

        LocalDateTime truncado = switch (campo.toLowerCase(Locale.ROOT)) {
            case "microseconds" -> local.truncatedTo(ChronoUnit.MICROS);
            case "milliseconds" -> local.truncatedTo(ChronoUnit.MILLIS);
            case "second" -> local.truncatedTo(ChronoUnit.SECONDS);
            case "minute" -> local.truncatedTo(ChronoUnit.MINUTES);
            case "hour" -> local.truncatedTo(ChronoUnit.HOURS);
            case "day" -> dia.atStartOfDay();
            case "week" -> dia.with(DayOfWeek.MONDAY).atStartOfDay();
            case "month" -> dia.withDayOfMonth(1).atStartOfDay();
            case "quarter" -> dia.withDayOfMonth(1).withMonth((dia.getMonthValue() - 1) / 3 * 3 + 1).atStartOfDay();
            case "year" -> dia.withDayOfYear(1).atStartOfDay();
            default -> throw new IllegalArgumentException("DATE_TRUNC no admite '" + campo
                    + "': usa second, minute, hour, day, week, month, quarter o year");
        };

        return valor instanceof Instant ? truncado.atZone(zona).toInstant() : truncado;
    }
}
