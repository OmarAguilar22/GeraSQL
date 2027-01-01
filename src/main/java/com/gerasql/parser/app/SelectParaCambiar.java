package com.gerasql.parser.app;

// SELECT ... FOR UPDATE: otra transacción no puede cambiar esas filas hasta que esta termine
public record SelectParaCambiar(Select select) implements Statement {
}
