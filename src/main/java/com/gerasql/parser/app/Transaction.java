package com.gerasql.parser.app;

public record Transaction(Tipo tipo) implements Statement {

    public enum Tipo {
        BEGIN, COMMIT, ROLLBACK
    }
}
