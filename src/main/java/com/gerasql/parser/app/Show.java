package com.gerasql.parser.app;

// Lo que hay en la base y el usuario puede ver. que es COLUMNS, INDEXES, FOREIGN KEYS o SEQUENCES
public record Show(String que) implements Statement {
}
