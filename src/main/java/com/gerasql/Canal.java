package com.gerasql;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

// Mensajes entre cliente y servidor: longitud y texto en UTF-8.
// El cliente envía el saludo, usuario y contraseña, y luego instrucciones. Cada respuesta son cero o más partes
// [ PARTE | texto ] y termina con [ CORRECTA o ERROR | en transacción | texto ]
class Canal implements Closeable {

    // El saludo elige cómo llegan los resultados: como los muestra la consola, o en JSON para los conectores.
    // Cambiar el número si un conector anterior dejaría de entender al servidor
    static final String SALUDO_TEXTO = "GeraSQL/1 texto";
    static final String SALUDO_JSON = "GeraSQL/1 json";

    // Después de identificarse ya no se usan estos mensajes, sino los de Replica
    static final String SALUDO_REPLICA = "GeraSQL/1 replica";

    // Un cliente no debe poder reservar la memoria que quiera en el servidor, y menos sin identificarse
    static final int MAX_CREDENCIAL = 1024;
    static final int MAX_PETICION = 40 << 20;

    private static final int PARTE = 0;
    private static final int CORRECTA = 1;
    private static final int ERROR = 2;

    private final Closeable socket;
    private final DataInputStream entrada;
    private final DataOutputStream salida;

    Canal(SocketChannel socket) {
        this(socket, Channels.newInputStream(socket), Channels.newOutputStream(socket));
    }

    Canal(Closeable socket, InputStream entrada, OutputStream salida) {
        this.socket = socket;
        this.entrada = new DataInputStream(new BufferedInputStream(entrada));
        this.salida = new DataOutputStream(new BufferedOutputStream(salida));
    }

    record Respuesta(boolean correcta, boolean enTransaccion, String texto) {
    }

    DataInputStream entrada() {
        return entrada;
    }

    DataOutputStream salida() {
        return salida;
    }

    void enviar(String texto) throws IOException {
        byte[] bytes = texto.getBytes(StandardCharsets.UTF_8);
        salida.writeInt(bytes.length);
        salida.write(bytes);
        salida.flush();
    }

    String recibir(int maximo) throws IOException {

        int longitud = entrada.readInt();

        if (longitud < 0 || longitud > maximo) {
            throw new IOException("Mensaje demasiado largo");
        }

        byte[] bytes = new byte[longitud];
        entrada.readFully(bytes);

        return new String(bytes, StandardCharsets.UTF_8);
    }

    void enviarParte(String texto) throws IOException {
        salida.writeByte(PARTE);
        enviar(texto);
    }

    void responder(Respuesta respuesta) throws IOException {
        salida.writeByte(respuesta.correcta() ? CORRECTA : ERROR);
        salida.writeBoolean(respuesta.enTransaccion());
        enviar(respuesta.texto());
    }

    Respuesta recibirRespuesta(Consumer<String> partes) throws IOException {

        int clase = entrada.readByte();

        while (clase == PARTE) {
            partes.accept(recibir(Integer.MAX_VALUE - 8));
            clase = entrada.readByte();
        }

        return new Respuesta(clase == CORRECTA, entrada.readBoolean(), recibir(Integer.MAX_VALUE - 8));
    }

    @Override
    public void close() throws IOException {
        socket.close();
    }
}
