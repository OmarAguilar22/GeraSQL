package com.gerasql.parser.app;

import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Constraint;

import java.util.List;

public record CreateTable(
        String tableName,
        boolean siNoExiste,
        List<Column> columnas,
        List<String> noNulas,
        List<Constraint> restricciones
) implements Statement {
}
