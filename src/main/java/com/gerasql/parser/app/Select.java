package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;
import com.gerasql.parser.dto.Order;

import java.util.List;

// where, having, limite y desplazamiento son null si no se indicaron.
// columnas vacía equivale a "*"; tablas vacía es un SELECT sin FROM
public record Select(
        List<Columna> columnas,
        List<Tabla> tablas,
        Expression where,
        List<Expression> grupo,
        Expression having,
        List<Order> orden,
        Expression limite,
        Expression desplazamiento
) implements Statement {

    // alias es null si no se indicó
    public record Columna(Expression expresion, String alias) {
    }

    // on es null en la primera tabla. externa: LEFT o FULL JOIN. conserva: RIGHT o FULL JOIN, salen también
    // las filas de esta tabla sin coincidencias
    public record Tabla(String nombre, String alias, Expression on, boolean externa, boolean conserva) {
    }
}
