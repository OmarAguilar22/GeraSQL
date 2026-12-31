package com.gerasql.parser.dto;

import com.gerasql.parser.app.Select;

import java.util.List;

public sealed interface Expression {

    // Integer, BigDecimal, Double, String, Boolean o null
    record Literal(Object valor) implements Expression {
    }

    // Columna o variable. calificador es la tabla, su alias, NEW u OLD; null si no se indicó
    record Nombre(String calificador, String nombre) implements Expression {
    }

    // Aritmética, comparaciones, AND y OR
    record Binaria(String operador, Expression izquierda, Expression derecha) implements Expression {
    }

    record Negacion(Expression expresion) implements Expression {
    }

    record EsNulo(Expression expresion) implements Expression {
    }

    record Llamada(String nombre, List<Expression> argumentos) implements Expression {
    }

    // CAST(expresion AS tipo)
    record Conversion(Expression expresion, String tipo) implements Expression {
    }

    // COUNT, SUM, AVG, MIN o MAX. argumento es null en COUNT(*)
    record Agregado(String funcion, Expression argumento) implements Expression {
    }

    record Subconsulta(Select select) implements Expression {
    }

    record Existe(Select select) implements Expression {
    }

    record EnLista(Expression expresion, List<Expression> valores) implements Expression {
    }

    record EnSubconsulta(Expression expresion, Select select) implements Expression {
    }
}
