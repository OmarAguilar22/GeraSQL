package com.gerasql.parser.app;

import com.gerasql.parser.dto.Expression;

public class Delete implements Statement {

    private final String tableName;
    private final Expression where;

    public Delete(String tableName, Expression where) {
        this.tableName = tableName;
        this.where = where;
    }

    public String getTableName() {
        return tableName;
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
