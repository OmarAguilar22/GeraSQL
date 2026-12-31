package com.gerasql.storage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.zip.CRC32;

// Archivo aparte con la última transacción: delata que se restauró una copia antigua.
// Se escribe en su sitio, alternando entre dos copias: un corte solo puede estropear una
class Testigo implements AutoCloseable {

    private static final int SELLO = 32;
    private static final int COPIA = 8 + SELLO + 8;

    private final Path ruta;
    private final RandomAccessFile archivo;

    Testigo(Path ruta) throws IOException {
        this.ruta = ruta;
        archivo = Pager.abrirPrivado(ruta);
    }

    void comprobar(long contador, byte[] sello) throws IOException {

        byte[] bytes = new byte[(int) Math.min(archivo.length(), 2 * COPIA)];
        archivo.seek(0);
        archivo.readFully(bytes);

        ByteBuffer ultima = ultima(bytes);

        // Puede ir por detrás de la base, nunca por delante
        if (ultima != null) {

            long anotado = ultima.getLong(0);

            if (contador < anotado || contador == anotado
                    && !Arrays.equals(sello, Arrays.copyOfRange(ultima.array(), 8, 8 + SELLO))) {
                throw new IllegalStateException("La base de datos es una copia anterior a la última transacción. "
                        + "Si la restauraste a propósito, borra " + ruta);
            }
        }

        guardar(contador, sello);
    }

    // null si está vacío
    private ByteBuffer ultima(byte[] bytes) {

        if (bytes.length == 0) {
            return null;
        }

        ByteBuffer mejor = null;

        for (int inicio = 0; inicio + COPIA <= bytes.length; inicio += COPIA) {

            ByteBuffer copia = ByteBuffer.wrap(Arrays.copyOfRange(bytes, inicio, inicio + COPIA));

            if (copia.getLong(COPIA - 8) == crc(copia.array()) && (mejor == null || copia.getLong(0) > mejor.getLong(0))) {
                mejor = copia;
            }
        }

        // Hasta la versión 4 era un texto: "contador sello"
        if (mejor == null && bytes[0] >= '0' && bytes[0] <= '9') {
            String[] partes = new String(bytes, StandardCharsets.US_ASCII).trim().split(" ");
            mejor = ByteBuffer.allocate(COPIA).putLong(Long.parseLong(partes[0])).put(HexFormat.of().parseHex(partes[1]));
        }

        if (mejor == null) {
            throw new IllegalStateException("El archivo " + ruta + " está dañado");
        }

        return mejor;
    }

    void guardar(long contador, byte[] sello) throws IOException {

        ByteBuffer copia = ByteBuffer.allocate(COPIA).putLong(contador).put(sello);
        copia.putLong(COPIA - 8, crc(copia.array()));

        archivo.seek(contador % 2 * COPIA);
        archivo.write(copia.array());

        // La otra mitad puede tener restos del formato de texto, que no superan la comprobación
        archivo.getChannel().force(false);
    }

    private static long crc(byte[] copia) {
        CRC32 crc = new CRC32();
        crc.update(copia, 0, COPIA - 8);
        return crc.getValue();
    }

    @Override
    public void close() throws IOException {
        archivo.close();
    }
}
