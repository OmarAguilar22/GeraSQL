package com.gerasql.storage;

import java.io.BufferedInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.AbstractSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.zip.CRC32;

// Transacciones una tras otra: [ firma | número de bloques | CRC32 ] y luego [ id | bloque ]...
// El CRC32 detecta escrituras a medias; que sea auténtico lo comprueba Pager al iniciar sesión
class Wal implements AutoCloseable {

    private static final int FIRMA_SIN_CIFRAR = 0x47574131; // "GWA1"
    private static final int FIRMA = 0x47574132; // "GWA2"
    private static final int HEADER = 16;
    private static final int REGISTRO = 4 + Cifrado.BLOQUE;

    private final Path ruta;
    private final RandomAccessFile archivo;
    private final FileChannel canal;

    // Dónde empieza la siguiente transacción
    private long fin;

    Wal(Path baseDeDatos) throws IOException {
        ruta = Path.of(baseDeDatos + "-wal");
        archivo = Pager.abrirPrivado(ruta);
        canal = archivo.getChannel();
    }

    long tamano() {
        return fin;
    }

    // Añade una transacción y devuelve la posición de cada bloque. No está confirmada hasta llamar a sincronizar
    // Los bloques se piden de uno en uno: no tienen que caber todos en memoria
    Map<Integer, Long> agregar(int cantidad, Iterator<Map.Entry<Integer, byte[]>> bloques) throws IOException {

        Map<Integer, Long> posiciones = new TreeMap<>();
        CRC32 crc = new CRC32();
        long posicion = fin + HEADER;

        // Los bloques se juntan para no hacer una escritura por cada uno
        ByteBuffer salida = ByteBuffer.allocate(Math.min(cantidad, 64) * REGISTRO);

        while (bloques.hasNext()) {

            Map.Entry<Integer, byte[]> bloque = bloques.next();

            if (salida.remaining() < REGISTRO) {
                posicion = escribir(salida, posicion);
            }

            posiciones.put(bloque.getKey(), posicion + salida.position() + 4);
            crc.update(salida.array(), salida.putInt(bloque.getKey()).put(bloque.getValue()).position() - REGISTRO, REGISTRO);
        }

        posicion = escribir(salida, posicion);
        escribir(ByteBuffer.allocate(HEADER).putInt(FIRMA).putInt(cantidad).putLong(crc.getValue()), fin);
        fin = posicion;

        return posiciones;
    }

    private long escribir(ByteBuffer salida, long posicion) throws IOException {

        salida.flip();

        while (salida.hasRemaining()) {
            posicion += canal.write(salida, posicion);
        }

        salida.clear();

        return posicion;
    }

    // Al volver, lo agregado sobrevive a un corte de luz
    void sincronizar() throws IOException {
        canal.force(false);
    }

    byte[] leer(long posicion) throws IOException {
        return Pager.leer(canal, posicion, Cifrado.BLOQUE);
    }

    // Dónde está un bloque y cuánto ocupa
    private record Lugar(long posicion, int cantidad) {
    }

    // Lee cada bloque al pedirlo: una transacción puede ser más grande que la memoria
    private final class Bloques extends AbstractMap<Integer, byte[]> {

        private final TreeMap<Integer, Lugar> lugares = new TreeMap<>();

        @Override
        public byte[] get(Object id) {

            Lugar lugar = lugares.get(id);

            try {
                return lugar == null ? null : Pager.leer(canal, lugar.posicion(), lugar.cantidad());
            } catch (IOException e) {
                throw new UncheckedIOException("No se pudo leer el WAL", e);
            }
        }

        @Override
        public boolean containsKey(Object id) {
            return lugares.containsKey(id);
        }

        @Override
        public Set<Integer> keySet() {
            return lugares.keySet();
        }

        @Override
        public Set<Entry<Integer, byte[]>> entrySet() {
            return new AbstractSet<>() {

                @Override
                public Iterator<Entry<Integer, byte[]>> iterator() {
                    Iterator<Integer> ids = lugares.keySet().iterator();
                    return new Iterator<>() {

                        @Override
                        public boolean hasNext() {
                            return ids.hasNext();
                        }

                        @Override
                        public Entry<Integer, byte[]> next() {
                            Integer id = ids.next();
                            return Map.entry(id, get(id));
                        }
                    };
                }

                @Override
                public int size() {
                    return lugares.size();
                }
            };
        }
    }

    // Cómo quedan las páginas tras todas las transacciones completas; vacío si no hay ninguna
    Map<Integer, byte[]> recuperar() throws IOException {

        Bloques paginas = new Bloques();
        long posicion = 0;

        while (true) {

            Bloques transaccion = leerTransaccion(posicion);

            // Tras vaciar el archivo podrían reaparecer transacciones viejas: su número no sería el siguiente
            if (transaccion.isEmpty() || !paginas.isEmpty() && !esSiguiente(paginas.get(0), transaccion.get(0))) {
                return paginas;
            }

            paginas.lugares.putAll(transaccion.lugares);
            posicion += HEADER + (long) transaccion.size() * (4 + transaccion.lugares.firstEntry().getValue().cantidad());
        }
    }

    private static boolean esSiguiente(byte[] anterior, byte[] encabezado) {
        return anterior != null && encabezado != null
                && Cifrado.contador(encabezado) == Cifrado.contador(anterior) + 1;
    }

    private Bloques leerTransaccion(long inicio) throws IOException {

        if (archivo.length() < inicio + HEADER) {
            return new Bloques();
        }

        // Con un búfer: son muchas lecturas seguidas
        DataInputStream archivo = new DataInputStream(new BufferedInputStream(Channels.newInputStream(canal.position(inicio)), 1 << 16));

        int firma = archivo.readInt();
        int numPaginas = archivo.readInt();
        long esperado = archivo.readLong();

        // Un WAL de la versión sin cifrar puede seguir pendiente al actualizar
        int bloque = firma == FIRMA_SIN_CIFRAR ? Page.SIZE : Cifrado.BLOQUE;

        if (firma != FIRMA && firma != FIRMA_SIN_CIFRAR || numPaginas < 0
                || canal.size() < inicio + HEADER + (long) numPaginas * (4 + bloque)) {
            return new Bloques();
        }

        Bloques paginas = new Bloques();
        CRC32 crc = new CRC32();

        for (int i = 0; i < numPaginas; i++) {

            byte[] registro = new byte[4 + bloque];
            archivo.readFully(registro);
            crc.update(registro);

            int pageId = ByteBuffer.wrap(registro).getInt();
            Lugar lugar = new Lugar(inicio + HEADER + (long) i * (4 + bloque) + 4, bloque);

            if (pageId < 0 || paginas.lugares.put(pageId, lugar) != null) {
                return new Bloques();
            }
        }

        return crc.getValue() == esperado ? paginas : new Bloques();
    }

    void vaciar() throws IOException {
        archivo.setLength(0);
        fin = 0;
    }

    // Un WAL con contenido se conserva para la próxima apertura
    @Override
    public void close() throws IOException {

        // Cerrar dos veces no es un error
        if (!canal.isOpen()) {
            return;
        }

        boolean vacio = archivo.length() == 0;

        archivo.close();

        if (vacio) {
            Files.deleteIfExists(ruta);
        }
    }
}
