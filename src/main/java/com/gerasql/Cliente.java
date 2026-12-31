package com.gerasql;

import javax.net.ssl.SSLSocket;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.SocketChannel;
import java.nio.file.Path;
import java.util.function.Consumer;

// También sirve para conectarse desde otros programas en Java
public class Cliente implements Conexion {

    private final Canal canal;
    private boolean enTransaccion;
    private boolean saludado;

    public Cliente(Path socket) {
        try {
            canal = new Canal(SocketChannel.open(UnixDomainSocketAddress.of(socket)));
        } catch (IOException e) {
            throw new UncheckedIOException("No se pudo conectar con el servidor en " + socket
                    + ". ¿Está en marcha y tu usuario pertenece al grupo gerasql?", e);
        }
    }

    // huella: la que muestra el servidor al arrancar. Si no coincide, no se envía nada.
    // clave: la clave de red del servidor
    public Cliente(InetSocketAddress direccion, String huella, String clave) throws IOException {
        SSLSocket socket = Tls.conectar(direccion, huella);
        canal = ClaveDeRed.canal(socket, socket.getInputStream(), socket.getOutputStream(), clave, false);
    }

    public boolean iniciarSesion(String usuario, String password) {
        try {

            if (!saludado) {
                canal.enviar(Canal.SALUDO_TEXTO);
                saludado = true;
            }

            canal.enviar(usuario);
            canal.enviar(password);

            Canal.Respuesta respuesta = canal.recibirRespuesta(parte -> { });

            // Con usuario o contraseña incorrectos no trae texto
            if (!respuesta.correcta() && !respuesta.texto().isEmpty()) {
                throw new IllegalStateException(respuesta.texto());
            }

            return respuesta.correcta();

        } catch (IOException e) {
            throw new UncheckedIOException("El servidor cerró la conexión. Si es por red, comprueba la clave de red", e);
        }
    }

    @Override
    public void execute(String sql, Consumer<String> salida) {

        Canal.Respuesta respuesta;

        try {
            canal.enviar(sql);
            respuesta = canal.recibirRespuesta(salida);
        } catch (IOException e) {
            throw desconectado(e);
        }

        enTransaccion = respuesta.enTransaccion();

        if (!respuesta.correcta()) {
            throw new IllegalArgumentException(respuesta.texto());
        }
    }

    private static UncheckedIOException desconectado(IOException e) {
        return new UncheckedIOException("El servidor cerró la conexión. Lo que no se confirmó se perdió", e);
    }

    @Override
    public boolean isEnTransaccion() {
        return enTransaccion;
    }

    @Override
    public void close() {
        try {
            canal.close();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
