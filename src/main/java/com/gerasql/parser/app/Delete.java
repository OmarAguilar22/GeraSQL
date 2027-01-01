package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

import java.util.List;

public class Delete implements Modificacion {

    private final String tableName;
    private final Expression where;
    private final List<Select.Columna> devolver;

    public Delete(String tableName, Expression where, List<Select.Columna> devolver) {
        this.tableName = tableName;
        this.where = where;
        this.devolver = devolver;
    }

    @Override
    public String getTableName() {
        return tableName;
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
        return "DELETE FROM " + tableName
                + (where == null ? "" : " WHERE " + where);
    }
}
