package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;
import java.util.Map;

public class Update implements Modificacion {

    private final String tableName;
    private final Map<String, Expression> asignaciones;
    private final Expression where;
    private final List<Select.Columna> devolver;

    public Update(String tableName, Map<String, Expression> asignaciones, Expression where, List<Select.Columna> devolver) {
        this.tableName = tableName;
        this.asignaciones = asignaciones;
        this.where = where;
        this.devolver = devolver;
    }

    @Override
    public String getTableName() {
        return tableName;
    }

    public Map<String, Expression> getAsignaciones() {
        return asignaciones;
    }

    @Override
    public List<Select.Columna> getDevolver() {
        return devolver;
    }

    public Expression getWhere() {
        return where;
    }

    @Override
    public String toString() {
        return "UPDATE " + tableName + " SET " + asignaciones
                + (where == null ? "" : " WHERE " + where);
    }
}
