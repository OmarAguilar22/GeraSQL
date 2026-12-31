package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;

// Instrucciones que solo existen dentro de funciones, procedimientos y triggers
public sealed interface Control extends Statement {

    record Declare(String nombre, String tipo, Expression valor) implements Control {
    }

    record Assign(Expression.Nombre destino, Expression valor) implements Control {
    }

    record If(Expression condicion, List<Statement> si, List<Statement> no) implements Control {
    }

    record While(Expression condicion, List<Statement> cuerpo) implements Control {
    }

    record For(String fila, Select select, List<Statement> cuerpo) implements Control {
    }

    // FOR i IN 1..10. Los límites se calculan una sola vez, y los dos entran
    record ForRango(String variable, Expression desde, Expression hasta, List<Statement> cuerpo) implements Control {
    }

    record DeclareCursor(String nombre, Select select) implements Control {
    }

    record Open(String cursor) implements Control {
    }

    record Fetch(String cursor, List<Expression.Nombre> destinos) implements Control {
    }

    record Close(String cursor) implements Control {
    }

    // valor es null en procedimientos y triggers
    record Return(Expression valor) implements Control {
    }

    record Raise(Expression mensaje) implements Control {
    }
}
