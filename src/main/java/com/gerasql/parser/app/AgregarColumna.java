package com.gerasql.parser.app;

import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Constraint;

import java.util.List;

// ALTER TABLE ... ADD COLUMN. siNoExiste no falla si ya está
public record AgregarColumna(
        String tableName, boolean siNoExiste, Column columna, List<String> noNulas, List<Constraint> restricciones
) implements Statement {
}
