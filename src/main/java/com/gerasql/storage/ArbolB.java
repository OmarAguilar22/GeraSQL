package com.gerasql.storage;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.NoSuchElementException;
import java.util.function.IntConsumer;
import java.util.function.IntSupplier;

// Árbol B+ de claves ordenadas byte a byte. La raíz nunca cambia de página.
// Nodo: [ hoja (1) | relleno | número de claves (4) | primer hijo (8) ] y luego [ longitud | clave | hijo ]...
// En las hojas no hay hijos
class ArbolB {

    // Caben al menos tres en cada nodo
    static final int MAX_CLAVE = 1200;

    private static final int HEADER = 12;

    private final Paginas paginas;
    private final IntSupplier tomar;
    private final IntConsumer liberar;

    ArbolB(Paginas paginas, IntSupplier tomar, IntConsumer liberar) {
        this.paginas = paginas;
        this.tomar = tomar;
        this.liberar = liberar;
    }

    private static class Nodo {

        final boolean hoja;
        final List<byte[]> claves = new ArrayList<>();
        final List<Integer> hijos = new ArrayList<>();

        Nodo(boolean hoja) {
            this.hoja = hoja;
        }

        // Cuántas claves son menores o iguales: en un nodo interior, el hijo donde seguir
        int posicion(byte[] clave) {

            int desde = 0;
            int hasta = claves.size();

            while (desde < hasta) {

                int medio = (desde + hasta) / 2;

                if (Arrays.compareUnsigned(claves.get(medio), clave) <= 0) {
                    desde = medio + 1;
                } else {
                    hasta = medio;
                }
            }

            return desde;
        }

        int tamano(int desde, int hasta) {
            int total = HEADER;
            for (byte[] clave : claves.subList(desde, hasta)) {
                total += 2 + clave.length + (hoja ? 0 : 4);
            }
            return total;
        }
    }

    // La mitad derecha de un nodo que se dividió, y la primera clave que contiene
    private record Division(byte[] clave, int derecha) {
    }

    int crear() {
        int raiz = tomar.getAsInt();
        escribir(raiz, new Nodo(true));
        return raiz;
    }

    void insertar(int raiz, byte[] clave) {

        if (clave.length > MAX_CLAVE) {
            throw new IllegalArgumentException("El índice tiene demasiadas columnas");
        }

        Division division = insertarEn(raiz, clave);

        if (division == null) {
            return;
        }

        int izquierda = tomar.getAsInt();
        Nodo nueva = new Nodo(false);

        copiar(raiz, izquierda);
        nueva.hijos.add(izquierda);
        nueva.claves.add(division.clave());
        nueva.hijos.add(division.derecha());
        escribir(raiz, nueva);
    }

    private Division insertarEn(int pageId, byte[] clave) {

        Nodo nodo = leer(pageId);
        int posicion = nodo.posicion(clave);

        if (nodo.hoja) {
            nodo.claves.add(posicion, clave);
        } else {

            Division division = insertarEn(nodo.hijos.get(posicion), clave);

            if (division == null) {
                return null;
            }

            nodo.claves.add(posicion, division.clave());
            nodo.hijos.add(posicion + 1, division.derecha());
        }

        int total = nodo.claves.size();

        if (nodo.tamano(0, total) <= Page.SIZE) {
            escribir(pageId, nodo);
            return null;
        }

        // Al insertar en orden, dejar llena la izquierda aprovecha el doble el espacio
        int corte = total - 1;

        if (posicion < total - 1) {
            // A la mitad de lo que ocupa, no de la página: con claves largas, la derecha podría no caber
            int mitad = nodo.tamano(0, total) / 2;
            corte = 1;
            while (nodo.tamano(0, corte + 1) <= mitad) {
                corte++;
            }
        }

        Nodo izquierda = new Nodo(nodo.hoja);
        Nodo derecha = new Nodo(nodo.hoja);

        izquierda.claves.addAll(nodo.claves.subList(0, corte));
        derecha.claves.addAll(nodo.claves.subList(nodo.hoja ? corte : corte + 1, total));

        if (!nodo.hoja) {
            izquierda.hijos.addAll(nodo.hijos.subList(0, corte + 1));
            derecha.hijos.addAll(nodo.hijos.subList(corte + 1, total + 1));
        }

        int nueva = tomar.getAsInt();

        escribir(pageId, izquierda);
        escribir(nueva, derecha);

        return new Division(nodo.claves.get(corte), nueva);
    }

    void borrar(int raiz, byte[] clave) {

        borrarEn(raiz, clave, true);

        // Una raíz con un solo hijo sobra
        for (Nodo nodo = leer(raiz); !nodo.hoja && nodo.hijos.size() == 1; nodo = leer(raiz)) {
            int hijo = nodo.hijos.get(0);
            copiar(hijo, raiz);
            liberar.accept(hijo);
        }
    }

    // Devuelve true si el nodo quedó vacío: quien lo tiene debe quitarlo.
    // shortcut: los nodos medio vacíos no se juntan, hacerlo si tras borrar mucho sobra demasiado espacio
    private boolean borrarEn(int pageId, byte[] clave, boolean esRaiz) {

        Nodo nodo = leer(pageId);
        int posicion = nodo.posicion(clave);

        if (nodo.hoja) {

            if (posicion == 0 || !Arrays.equals(nodo.claves.get(posicion - 1), clave)) {
                throw new IllegalStateException("El índice no coincide con la tabla");
            }

            nodo.claves.remove(posicion - 1);

        } else {

            int hijo = nodo.hijos.get(posicion);

            if (!borrarEn(hijo, clave, false)) {
                return false;
            }

            liberar.accept(hijo);
            nodo.hijos.remove(posicion);

            if (!nodo.claves.isEmpty()) {
                nodo.claves.remove(Math.max(posicion - 1, 0));
            }
        }

        boolean vacio = nodo.hoja ? nodo.claves.isEmpty() : nodo.hijos.isEmpty();

        if (vacio && !esRaiz) {
            return true;
        }

        escribir(pageId, vacio ? new Nodo(true) : nodo);

        return false;
    }

    void eliminar(int pageId) {
        leer(pageId).hijos.forEach(this::eliminar);
        liberar.accept(pageId);
    }

    // Claves desde una hasta otra, incluidas las que empiezan por hasta. Va leyendo hoja a hoja
    Iterator<byte[]> rango(int raiz, byte[] desde, byte[] hasta) {
        return new Iterator<>() {

            // Primera clave de la hoja siguiente; null si la actual es la última
            private byte[] siguiente = desde;
            private List<byte[]> hoja = List.of();
            private int i;

            @Override
            public boolean hasNext() {

                while (i == hoja.size() && siguiente != null) {
                    cargar();
                }

                return i < hoja.size() && dentro(hoja.get(i));
            }

            private boolean dentro(byte[] clave) {
                return Arrays.compareUnsigned(clave, hasta) <= 0 || empiezaPor(clave, hasta);
            }

            private void cargar() {

                byte[] buscada = siguiente;
                Nodo nodo = leer(raiz);

                siguiente = null;

                while (!nodo.hoja) {

                    int posicion = nodo.posicion(buscada);

                    if (posicion < nodo.claves.size()) {
                        siguiente = nodo.claves.get(posicion);
                    }

                    nodo = leer(nodo.hijos.get(posicion));
                }

                hoja = nodo.claves;
                i = nodo.posicion(buscada);

                // posicion ya pasó de la que es igual
                if (i > 0 && Arrays.equals(hoja.get(i - 1), buscada)) {
                    i--;
                }
            }

            @Override
            public byte[] next() {

                if (!hasNext()) {
                    throw new NoSuchElementException();
                }

                return hoja.get(i++);
            }
        };
    }

    static boolean empiezaPor(byte[] clave, byte[] prefijo) {
        return clave.length >= prefijo.length
                && Arrays.equals(clave, 0, prefijo.length, prefijo, 0, prefijo.length);
    }

    private Nodo leer(int pageId) {

        ByteBuffer datos = paginas.pagina(pageId).getDatos().duplicate();
        Nodo nodo = new Nodo(datos.get(0) == 1);
        int claves = datos.getInt(4);

        if (!nodo.hoja) {
            nodo.hijos.add(datos.getInt(8));
        }

        datos.position(HEADER);

        for (int k = 0; k < claves; k++) {

            byte[] clave = new byte[datos.getShort()];

            datos.get(clave);
            nodo.claves.add(clave);

            if (!nodo.hoja) {
                nodo.hijos.add(datos.getInt());
            }
        }

        return nodo;
    }

    private void escribir(int pageId, Nodo nodo) {

        ByteBuffer datos = paginas.modificable(pageId).getDatos().duplicate();

        datos.put(0, (byte) (nodo.hoja ? 1 : 0)).putInt(4, nodo.claves.size());
        datos.putInt(8, nodo.hoja ? -1 : nodo.hijos.get(0));
        datos.position(HEADER);

        for (int k = 0; k < nodo.claves.size(); k++) {

            datos.putShort((short) nodo.claves.get(k).length).put(nodo.claves.get(k));

            if (!nodo.hoja) {
                datos.putInt(nodo.hijos.get(k + 1));
            }
        }
    }

    private void copiar(int origen, int destino) {
        paginas.modificable(destino).getDatos().put(0, paginas.pagina(origen).bytes());
    }
}
