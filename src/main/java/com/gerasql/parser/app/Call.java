package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;

public record Call(String nombre, List<Expression> argumentos) implements Statement {
}
