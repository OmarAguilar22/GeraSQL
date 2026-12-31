package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.Map;

public class Update implements Statement {

    private final String tableName;
    private final Map<String, Expression> asignaciones;
    private final Expression where;

    public Update(String tableName, Map<String, Expression> asignaciones, Expression where) {
        this.tableName = tableName;
        this.asignaciones = asignaciones;
        this.where = where;
    }

    public String getTableName() {
        return tableName;
    }

    public Map<String, Expression> getAsignaciones() {
        return asignaciones;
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
