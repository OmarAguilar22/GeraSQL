package com.gerasql.parser.app;

import java.util.List;

// Bloque anónimo: DO BEGIN ... END o DECLARE ... BEGIN ... END. Se ejecuta una vez y no se guarda
public record Bloque(List<Statement> cuerpo) implements Statement {
}
