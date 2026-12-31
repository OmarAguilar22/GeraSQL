package com.gerasql.parser.app;

public record CreateJob(String nombre, String cron, Statement accion) implements Statement {
}
