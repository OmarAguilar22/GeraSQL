package com.gerasql.storage;

import com.gerasql.parser.dto.Column;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.IntFunction;

// Cada valor: 1 byte (0 = NULL, 1 = aquí, 2 = en otras páginas) y luego sus bytes. Los de longitud variable
// llevan delante la longitud, y los que están en otras páginas, además, la primera de ellas
class RowSerializer {

    private static final int FUERA = 9;

    // guardarFuera guarda un valor en otras páginas y devuelve la primera
    static byte[] serializar(List<Object> valores, Function<byte[], Integer> guardarFuera) {

        List<byte[]> partes = new ArrayList<>();
        boolean[] fuera = new boolean[valores.size()];
        int total = 0;

        for (Object valor : valores) {

            byte[] bytes = valor == null ? null : Tipos.bytes(valor);

            partes.add(bytes);
            total += tamano(valor, bytes);
        }

        // Sacar primero los más largos
        while (total > Page.MAX_FILA) {

            int mayor = -1;

            for (int k = 0; k < fuera.length; k++) {
                if (!fuera[k] && valores.get(k) != null && Tipos.esVariable(Tipos.de(valores.get(k)))
                        && (mayor == -1 || partes.get(k).length > partes.get(mayor).length)) {
                    mayor = k;
                }
            }

            if (mayor == -1 || tamano(valores.get(mayor), partes.get(mayor)) <= FUERA) {
                throw new IllegalArgumentException(
                        "La fila ocupa " + total + " bytes y el máximo es " + Page.MAX_FILA
                );
            }

            fuera[mayor] = true;
            total += FUERA - tamano(valores.get(mayor), partes.get(mayor));
        }

        ByteBuffer salida = ByteBuffer.allocate(total);

        for (int k = 0; k < fuera.length; k++) {

            byte[] bytes = partes.get(k);

            if (bytes == null) {
                salida.put((byte) 0);
            } else if (fuera[k]) {
                salida.put((byte) 2).putInt(bytes.length).putInt(guardarFuera.apply(bytes));
            } else if (Tipos.esVariable(Tipos.de(valores.get(k)))) {
                salida.put((byte) 1).putInt(bytes.length).put(bytes);
            } else {
                salida.put((byte) 1).put(bytes);
            }
        }

        return salida.array();
    }

    private static int tamano(Object valor, byte[] bytes) {
        return bytes == null ? 1 : bytes.length + (Tipos.esVariable(Tipos.de(valor)) ? 5 : 1);
    }

    static Row deserializar(byte[] bytes, List<Column> columnas, IntFunction<byte[]> leerFuera) {

        ByteBuffer entrada = ByteBuffer.wrap(bytes);
        List<Object> valores = new ArrayList<>(columnas.size());

        for (Column columna : columnas) {

            // Se guardó antes de añadir esta columna a la tabla
            if (!entrada.hasRemaining()) {
                valores.add(null);
                continue;
            }

            byte donde = entrada.get();

            if (donde == 0) {
                valores.add(null);
                continue;
            }

            int longitud = Tipos.esVariable(columna.getTipo()) ? entrada.getInt() : Tipos.tamano(columna.getTipo());

            if (donde == 2) {
                valores.add(Tipos.leer(leerFuera.apply(entrada.getInt()), columna.getTipo()));
                continue;
            }

            byte[] valor = new byte[longitud];

            entrada.get(valor);
            valores.add(Tipos.leer(valor, columna.getTipo()));
        }

        return new Row(valores);
    }
}
