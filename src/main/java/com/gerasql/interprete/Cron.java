package com.gerasql.interprete;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.BitSet;

// "minuto hora día mes día_de_semana", como en Linux: *, números, 1-5, 1,15 y */10. Domingo es 0 o 7
class Cron {

    private final BitSet minutos;
    private final BitSet horas;
    private final BitSet dias;
    private final BitSet meses;
    private final BitSet semana;
    private final boolean cualquierDia;
    private final boolean cualquierSemana;

    Cron(String texto) {

        String[] campos = texto.trim().split("\\s+");

        if (campos.length != 5) {
            throw new IllegalArgumentException(
                    "El horario necesita 5 campos: minuto hora día mes día_de_semana"
            );
        }

        minutos = leer(campos[0], 0, 59);
        horas = leer(campos[1], 0, 23);
        dias = leer(campos[2], 1, 31);
        meses = leer(campos[3], 1, 12);
        semana = leer(campos[4], 0, 7);
        cualquierDia = campos[2].startsWith("*");
        cualquierSemana = campos[4].startsWith("*");

        if (semana.get(7)) {
            semana.set(0);
        }
    }

    // El primer minuto que cumple el horario después de desde
    LocalDateTime siguiente(LocalDateTime desde) {

        LocalDateTime inicio = desde.withSecond(0).withNano(0).plusMinutes(1);

        // Ocho años bastan para cualquier 29 de febrero
        for (LocalDate dia = inicio.toLocalDate(); dia.isBefore(desde.toLocalDate().plusYears(8).plusDays(2)); dia = dia.plusDays(1)) {

            if (!cumple(dia)) {
                continue;
            }

            for (int hora = horas.nextSetBit(0); hora >= 0; hora = horas.nextSetBit(hora + 1)) {
                for (int minuto = minutos.nextSetBit(0); minuto >= 0; minuto = minutos.nextSetBit(minuto + 1)) {

                    LocalDateTime momento = dia.atTime(hora, minuto);

                    if (!momento.isBefore(inicio)) {
                        return momento;
                    }
                }
            }
        }

        throw new IllegalArgumentException("El horario nunca se cumple");
    }

    // Igual que cron: si se indican el día del mes y el de la semana, basta con uno
    private boolean cumple(LocalDate dia) {

        boolean mes = dias.get(dia.getDayOfMonth());
        boolean deSemana = semana.get(dia.getDayOfWeek().getValue() % 7);

        return meses.get(dia.getMonthValue())
                && (cualquierDia || cualquierSemana ? mes && deSemana : mes || deSemana);
    }

    private static BitSet leer(String campo, int minimo, int maximo) {

        BitSet valores = new BitSet();

        for (String parte : campo.split(",", -1)) {

            String[] paso = parte.split("/", -1);
            String[] rango = paso[0].split("-", -1);

            try {

                boolean todos = paso[0].equals("*");
                int desde = todos ? minimo : Integer.parseInt(rango[0]);
                int hasta = todos || rango.length == 1 && paso.length == 2 ? maximo
                        : Integer.parseInt(rango[rango.length - 1]);
                int salto = paso.length == 1 ? 1 : Integer.parseInt(paso[1]);

                if (paso.length > 2 || rango.length > 2 || desde < minimo || hasta > maximo || desde > hasta || salto < 1) {
                    throw new NumberFormatException();
                }

                for (int valor = desde; valor <= hasta; valor += salto) {
                    valores.set(valor);
                }

            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Horario no válido: " + campo);
            }
        }

        return valores;
    }
}
