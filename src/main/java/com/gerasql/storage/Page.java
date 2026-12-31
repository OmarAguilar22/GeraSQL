package com.gerasql.storage;

import java.nio.ByteBuffer;

// Página ranurada: [ encabezado | slots -> | espacio libre | <- filas ]
// Encabezado: numSlots, freeDataOffset, nextPageId. Slot: offset, length (-1 = vacío)
public class Page {

    public static final int SIZE = 4096;

    private static final int HEADER = 12;
    private static final int SLOT = 8;

    // La fila más grande que cabe en una página vacía
    public static final int MAX_FILA = SIZE - HEADER - SLOT;

    private final ByteBuffer datos;
    private final byte[] bytes;

    // La que se puede modificar
    Page(byte[] bytes) {
        this(bytes, ByteBuffer.wrap(bytes));
    }

    private Page(byte[] bytes, ByteBuffer datos) {
        this.bytes = bytes;
        this.datos = datos;
    }

    // Ve los mismos datos, pero intentar cambiarlos lanza una excepción
    static Page soloLectura(byte[] bytes) {
        return new Page(bytes, ByteBuffer.wrap(bytes).asReadOnlyBuffer());
    }

    byte[] bytes() {
        return bytes;
    }

    public ByteBuffer getDatos() {
        return datos;
    }

    public void inicializar() {
        setNumSlots(0);
        setFreeDataOffset(SIZE);
        setNextPageId(-1);
    }

    public int getNumSlots() {
        return datos.getInt(0);
    }

    private void setNumSlots(int numSlots) {
        datos.putInt(0, numSlots);
    }

    private int getFreeDataOffset() {
        return datos.getInt(4);
    }

    private void setFreeDataOffset(int offset) {
        datos.putInt(4, offset);
    }

    public int getNextPageId() {
        return datos.getInt(8);
    }

    public void setNextPageId(int pageId) {
        datos.putInt(8, pageId);
    }

    private int offset(int slot) {
        return datos.getInt(HEADER + slot * SLOT);
    }

    private int length(int slot) {
        return datos.getInt(HEADER + slot * SLOT + 4);
    }

    private void setSlot(int slot, int offset, int length) {
        datos.putInt(HEADER + slot * SLOT, offset);
        datos.putInt(HEADER + slot * SLOT + 4, length);
    }

    // Devuelve null si el slot está vacío
    public byte[] leer(int slot) {

        if (length(slot) == -1) {
            return null;
        }

        byte[] fila = new byte[length(slot)];
        datos.get(offset(slot), fila);

        return fila;
    }

    // Bytes disponibles para filas y slots nuevos, contando los huecos de filas borradas
    public int espacioLibre() {

        int libre = SIZE - HEADER - getNumSlots() * SLOT;

        for (int slot = 0; slot < getNumSlots(); slot++) {
            libre -= Math.max(length(slot), 0);
        }

        return libre;
    }

    // Tamaño que hay que reservar para una fila, incluido su slot
    public static int espacioRequerido(byte[] fila) {
        return fila.length + SLOT;
    }

    // Devuelve el slot, o -1 si la fila no cabe
    public int insertar(byte[] fila) {

        if (espacioRequerido(fila) > espacioLibre()) {
            return -1;
        }

        int slot = 0;

        while (slot < getNumSlots() && length(slot) != -1) {
            slot++;
        }

        int finSlots = HEADER + Math.max(getNumSlots(), slot + 1) * SLOT;

        if (getFreeDataOffset() - finSlots < fila.length) {
            compactar();
        }

        if (slot == getNumSlots()) {
            setNumSlots(slot + 1);
        }

        int offset = getFreeDataOffset() - fila.length;

        datos.put(offset, fila);
        setFreeDataOffset(offset);
        setSlot(slot, offset, fila.length);

        return slot;
    }

    public void borrar(int slot) {

        setSlot(slot, -1, -1);

        // Los slots vacíos del final también devuelven su espacio
        int numSlots = getNumSlots();

        while (numSlots > 0 && length(numSlots - 1) == -1) {
            numSlots--;
        }

        setNumSlots(numSlots);
    }

    // Junta las filas vivas al final de la página
    private void compactar() {

        byte[] copia = bytes.clone();
        int libre = SIZE;

        for (int slot = 0; slot < getNumSlots(); slot++) {

            int length = length(slot);

            if (length != -1) {
                libre -= length;
                datos.put(libre, copia, offset(slot), length);
                setSlot(slot, libre, length);
            }
        }

        setFreeDataOffset(libre);
    }
}
