package com.gerasql;

import java.util.function.Consumer;

// La base abierta en este proceso, una sesión del servidor, o un cliente conectado a él
public interface Conexion extends AutoCloseable {

    // Lanza una excepción con el mensaje para el usuario si la instrucción falla.
    // Un resultado grande llega en varias partes, y puede fallar después de haber entregado algunas
    void execute(String sql, Consumer<String> salida);

    default String execute(String sql) {
        StringBuilder resultado = new StringBuilder();
        execute(sql, resultado::append);
        return resultado.toString();
    }

    boolean isEnTransaccion();

    @Override
    void close();
}
