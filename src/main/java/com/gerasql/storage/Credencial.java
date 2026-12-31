package com.gerasql.storage;

import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;

// Un secreto de 32 bytes cifrado con una contraseña: descifrarlo demuestra que se conoce.
// En el encabezado del archivo el secreto es la clave maestra; en el catálogo no sirve para nada más
public record Credencial(byte[] sal, int iteraciones, byte[] cifrado) {

    private static final int SAL = 16;
    private static final int SECRETO = 32;
    private static final int CIFRADO = Cifrado.NONCE + SECRETO + Cifrado.TAG;
    private static final int ITERACIONES = 600_000;
    private static final int MIN_PASSWORD = 12;

    // Un encabezado manipulado no debe poder colgar el inicio de sesión
    private static final int MAX_ITERACIONES = 2_000_000;

    public static final int BYTES = SAL + 4 + CIFRADO;

    static Credencial crear(String nombre, char[] password, byte[] secreto) {

        if (password.length < MIN_PASSWORD) {
            throw new IllegalArgumentException(
                    "La contraseña debe tener al menos " + MIN_PASSWORD + " caracteres"
            );
        }

        byte[] sal = Cifrado.aleatorio(SAL);

        return new Credencial(sal, ITERACIONES,
                Cifrado.cifrar(derivar(password, sal, ITERACIONES), contexto(nombre), secreto));
    }

    public static Credencial crear(String nombre, char[] password) {
        return crear(nombre, password, Cifrado.aleatorio(SECRETO));
    }

    // No la abre ninguna contraseña, pero cuesta lo mismo intentarlo
    public static Credencial imposible() {
        return new Credencial(Cifrado.aleatorio(SAL), ITERACIONES, Cifrado.aleatorio(CIFRADO));
    }

    public boolean acepta(String nombre, char[] password) {
        return abrir(nombre, password) != null;
    }

    // Devuelve null si la contraseña no es correcta
    byte[] abrir(String nombre, char[] password) {
        return Cifrado.descifrar(derivar(password, sal, iteraciones), contexto(nombre), cifrado);
    }

    public byte[] bytes() {
        return ByteBuffer.allocate(BYTES).put(sal).putInt(iteraciones).put(cifrado).array();
    }

    public static Credencial leer(byte[] bytes) {

        ByteBuffer entrada = ByteBuffer.wrap(bytes);
        byte[] sal = new byte[SAL];
        byte[] cifrado = new byte[CIFRADO];

        entrada.get(sal);
        int iteraciones = entrada.getInt();
        entrada.get(cifrado);

        if (iteraciones < 1 || iteraciones > MAX_ITERACIONES) {
            throw new IllegalStateException("El encabezado del archivo está dañado o fue alterado");
        }

        return new Credencial(sal, iteraciones, cifrado);
    }

    private static byte[] contexto(String nombre) {
        return nombre.getBytes(StandardCharsets.UTF_8);
    }

    private static SecretKey derivar(char[] password, byte[] sal, int iteraciones) {

        PBEKeySpec spec = new PBEKeySpec(password, sal, iteraciones, SECRETO * 8);

        try {
            byte[] bytes = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return new SecretKeySpec(bytes, "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        } finally {
            spec.clearPassword();
        }
    }
}
