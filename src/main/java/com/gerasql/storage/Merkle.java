package com.gerasql.storage;

import java.nio.ByteBuffer;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;

// Resume las huellas de todas las páginas. Cambiar una solo recalcula su camino hasta la raíz
class Merkle {

    // niveles[0] son las hojas; el último tiene un solo elemento
    private final List<List<byte[]>> niveles = new ArrayList<>();
    private final MessageDigest sha;

    Merkle(List<byte[]> huellas) {

        try {
            sha = MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }

        List<byte[]> nivel = new ArrayList<>();

        for (int id = 0; id < huellas.size(); id++) {
            nivel.add(hoja(id, huellas.get(id)));
        }

        niveles.add(nivel);

        while (nivel.size() > 1) {

            List<byte[]> superior = new ArrayList<>();

            for (int i = 0; i < nivel.size(); i += 2) {
                superior.add(padre(nivel, i));
            }

            niveles.add(superior);
            nivel = superior;
        }
    }

    // id puede ser el siguiente al último: añade una página
    void poner(int id, byte[] huella) {

        int i = id;
        byte[] valor = hoja(id, huella);

        for (int n = 0; ; n++) {

            if (n == niveles.size()) {
                niveles.add(new ArrayList<>());
            }

            List<byte[]> nivel = niveles.get(n);

            if (i == nivel.size()) {
                nivel.add(valor);
            } else {
                nivel.set(i, valor);
            }

            if (nivel.size() == 1) {
                return;
            }

            // Un nivel que acaba de pasar a tener dos elementos aún no tiene padre para el primero
            valor = padre(nivel, i & ~1);
            i /= 2;
        }
    }

    byte[] raiz() {
        int total = niveles.get(0).size();
        return resumir(2, ByteBuffer.allocate(4).putInt(total).array(),
                total == 0 ? new byte[0] : niveles.get(niveles.size() - 1).get(0));
    }

    private byte[] hoja(int id, byte[] huella) {
        return resumir(0, ByteBuffer.allocate(4).putInt(id).array(), huella);
    }

    // El último de un nivel impar sube solo
    private byte[] padre(List<byte[]> nivel, int i) {
        return i + 1 == nivel.size() ? nivel.get(i) : resumir(1, nivel.get(i), nivel.get(i + 1));
    }

    private byte[] resumir(int clase, byte[] a, byte[] b) {
        sha.update((byte) clase);
        sha.update(a);
        return sha.digest(b);
    }
}
