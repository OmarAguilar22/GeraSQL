package com.gerasql.catalog;

import com.gerasql.parser.dto.Column;
import com.gerasql.parser.dto.Privilege;
import com.gerasql.parser.dto.SystemPrivilege;
import com.gerasql.storage.Credencial;
import com.gerasql.storage.Page;
import com.gerasql.storage.Paginas;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;

// Página 0: firma, nextFreePageId, siguiente página del catálogo, longitud y datos.
// Lo que no cabe sigue en páginas enlazadas
public class Catalog {

    private static final int FIRMA = 0x47435435; // "GCT5"
    private static final int FIRMA_V4 = 0x47435434; // "GCT4": los índices no estaban en disco
    private static final int FIRMA_V3 = 0x47435433; // "GCT3": sin credenciales

    // Va tras el tipo de la columna, que nunca lo contiene: así vale el mismo formato
    private static final String DEFECTO = " DEFAULT ";

    // Tras el nombre de un índice: el tipo y los pasos de su ruta. Un paso no puede contenerlo
    public static final String RUTA = "\u0001";

    private static final int LONGITUD = 12;
    private static final int DATOS_PRIMERA = 16;
    private static final int DATOS = 12;

    private final Map<String, TableSchema> schemas = new HashMap<>();
    private final Map<String, User> usuarios = new TreeMap<>();

    // Dueño de cada función, procedimiento, paquete y trigger que no es de un administrador
    private final Map<String, String> duenos = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

    // Primera de la lista de páginas que dejaron las tablas borradas
    private int libre;

    private boolean versionAnterior;

    // Hay cambios que aún no están en las páginas
    private boolean cambiado;

    private final Paginas paginas;

    public Catalog(Paginas paginas) {
        this.paginas = paginas;
        cargar();
    }

    // =====================================
    // TABLAS
    // =====================================

    public void crearTabla(TableSchema schema) {

        String nombre = schema.getTableName().toUpperCase();

        if (schemas.containsKey(nombre)) {
            throw new IllegalArgumentException(
                    "La tabla '" + nombre + "' ya existe"
            );
        }

        schemas.put(nombre, schema);

        int pageId = tomarPagina();

        schema.setPaginas(pageId, pageId, 1);
        guardar();
    }

    public void eliminarTabla(TableSchema schema) {

        paginas.modificable(schema.getLastPageId()).setNextPageId(libre);
        libre = schema.getFirstPageId();

        schemas.remove(schema.getTableName());

        // Si no, otra tabla con el mismo nombre heredaría los permisos
        usuarios.values().forEach(u -> u.revocar(Privilege.DE_TABLA, schema.getTableName()));

        guardar();
    }

    // Enlaza una página nueva al final de la tabla y devuelve su id
    public int agregarPagina(TableSchema schema) {

        int pageId = tomarPagina();

        paginas.modificable(schema.getLastPageId()).setNextPageId(pageId);
        schema.setPaginas(schema.getFirstPageId(), pageId, schema.getPaginas() + 1);
        guardar();

        return pageId;
    }

    // Una página vacía, sin dueño
    public int tomarPagina() {

        if (libre == -1) {
            return paginas.nuevaPagina();
        }

        int pageId = libre;
        Page pagina = paginas.modificable(pageId);

        libre = pagina.getNextPageId();
        pagina.inicializar();
        guardar();

        return pageId;
    }

    public void liberarPagina(int pageId) {
        paginas.modificable(pageId).setNextPageId(libre);
        libre = pageId;
        guardar();
    }

    // Buscar esquema
    public TableSchema buscarTabla(String tableName) {

        String nombre = tableName.toUpperCase();

        TableSchema schema = schemas.get(nombre);

        if (schema == null) {
            throw new IllegalArgumentException(
                    "La tabla '" + nombre + "' no existe"
            );
        }

        return schema;
    }

    // Verificar existencia
    public boolean existeTabla(String tableName) {
        return schemas.containsKey(tableName.toUpperCase());
    }

    // Obtener todos los esquemas
    public Map<String, TableSchema> getSchemas() {
        return Map.copyOf(schemas);
    }

    public boolean puedeEjecutar(User usuario, String programa) {
        return usuario.puede(Privilege.EXECUTE, programa);
    }

    // Al borrar un programa: si no, otro con el mismo nombre heredaría el permiso
    public void olvidarEjecucion(String programa) {
        usuarios.values().forEach(u -> u.revocar(Set.of(Privilege.EXECUTE), programa));
        guardar();
    }

    public boolean puede(User usuario, Privilege privilegio, TableSchema schema) {
        return usuario.esDueno(schema.getDueno()) || usuario.puede(privilegio, schema.getTableName());
    }

    // =====================================
    // USUARIOS
    // =====================================

    public void crearUsuario(String nombre, boolean admin, Credencial credencial) {

        if (usuarios.containsKey(nombre)) {
            throw new IllegalArgumentException("El usuario '" + nombre + "' ya existe");
        }

        User usuario = new User(nombre, admin);

        usuario.setCredencial(credencial);
        usuarios.put(nombre, usuario);
        guardar();
    }

    public void cambiarCredencial(String nombre, Credencial credencial) {
        buscarUsuario(nombre).setCredencial(credencial);
        guardar();
    }

    // Quien llama debe guardar el catálogo
    public void importarCredenciales(Function<String, Credencial> ranuras) {
        usuarios.values().stream().filter(u -> u.getCredencial() == null)
                .forEach(u -> u.setCredencial(ranuras.apply(u.getNombre())));
    }

    public List<User> getUsuarios() {
        return List.copyOf(usuarios.values());
    }

    public boolean existeUsuario(String nombre) {
        return usuarios.containsKey(nombre);
    }

    public void eliminarUsuario(String nombre) {

        buscarUsuario(nombre);

        if (duenos.containsValue(nombre)
                || schemas.values().stream().anyMatch(s -> nombre.equals(s.getDueno()))) {
            throw new IllegalArgumentException("El usuario '" + nombre + "' tiene objetos: elimínalos antes");
        }

        usuarios.remove(nombre);
        guardar();
    }

    public User buscarUsuario(String nombre) {

        User usuario = usuarios.get(nombre);

        if (usuario == null) {
            throw new IllegalArgumentException("El usuario '" + nombre + "' no existe");
        }

        return usuario;
    }

    public void cambiarPrivilegios(String nombre, boolean conceder, Set<Privilege> privilegios, String tableName) {

        User usuario = buscarUsuario(nombre);

        if (conceder) {
            usuario.conceder(privilegios, tableName);
        } else {
            usuario.revocar(privilegios, tableName);
        }

        guardar();
    }

    public void cambiarCreacion(String nombre, boolean conceder, Set<SystemPrivilege> privilegios) {

        User usuario = buscarUsuario(nombre);

        if (conceder) {
            usuario.getCreacion().addAll(privilegios);
        } else {
            usuario.getCreacion().removeAll(privilegios);
        }

        guardar();
    }

    // =====================================
    // DUEÑOS DE PROGRAMAS
    // =====================================

    // null si es de un administrador
    public String duenoDe(String objeto) {
        return duenos.get(objeto);
    }

    public User usuarioDueno(String objeto) {
        return usuario(duenos.get(objeto));
    }

    public User usuarioDueno(TableSchema schema) {
        return usuario(schema.getDueno());
    }

    private User usuario(String dueno) {
        return dueno == null ? User.SISTEMA : buscarUsuario(dueno);
    }

    public void cambiarDueno(String objeto, String dueno) {

        if (dueno == null) {
            duenos.remove(objeto);
        } else {
            duenos.put(objeto, dueno);
        }

        guardar();
    }

    // =====================================
    // DISCO
    // =====================================

    // true si se leyó con el formato anterior: hay que llamar a guardar para convertirlo
    public boolean isVersionAnterior() {
        return versionAnterior;
    }

    // Los cambios quedan solo en memoria hasta llamar a escribirCambios
    public void guardar() {
        cambiado = true;
    }

    // Hay que llamarlo al terminar cada instrucción
    public void escribirCambios() {

        if (!cambiado) {
            return;
        }

        cambiado = false;
        paginas.catalogoCambiado();

        byte[] bytes = serializar();
        Page pagina = paginas.modificable(0);

        int firma = pagina.getDatos().getInt(0);

        if (firma != FIRMA && firma != FIRMA_V4 && firma != FIRMA_V3) {
            pagina.setNextPageId(-1);
        }

        pagina.getDatos().putInt(0, FIRMA);
        versionAnterior = false;

        pagina.getDatos().putInt(LONGITUD, bytes.length);

        int inicio = DATOS_PRIMERA;

        for (int escritos = 0; ; inicio = DATOS) {

            int cantidad = Math.min(Page.SIZE - inicio, bytes.length - escritos);

            pagina.getDatos().put(inicio, bytes, escritos, cantidad);
            escritos += cantidad;

            if (escritos == bytes.length) {
                return;
            }

            if (pagina.getNextPageId() == -1) {
                pagina.setNextPageId(paginas.nuevaPagina());
            }

            pagina = paginas.modificable(pagina.getNextPageId());
        }
    }

    // Descarta lo que haya en memoria y lo vuelve a leer
    public final void cargar() {

        schemas.clear();
        usuarios.clear();
        duenos.clear();
        libre = -1;
        cambiado = false;

        Page pagina = paginas.pagina(0);

        int firma = pagina.getDatos().getInt(0);

        versionAnterior = firma != FIRMA;

        if (versionAnterior && firma != FIRMA_V4 && firma != FIRMA_V3) {
            cargarVersionAnterior(pagina.getDatos().duplicate().position(8));
            return;
        }

        byte[] bytes = new byte[pagina.getDatos().getInt(LONGITUD)];
        int inicio = DATOS_PRIMERA;

        for (int leidos = 0; ; inicio = DATOS) {

            int cantidad = Math.min(Page.SIZE - inicio, bytes.length - leidos);

            pagina.getDatos().get(inicio, bytes, leidos, cantidad);
            leidos += cantidad;

            if (leidos == bytes.length) {
                break;
            }

            pagina = paginas.pagina(pagina.getNextPageId());
        }

        try {
            leer(new DataInputStream(new ByteArrayInputStream(bytes)), firma);
        } catch (IOException e) {
            throw new UncheckedIOException("El catálogo está dañado", e);
        }
    }

    private int contar(int primera) {

        int total = 0;

        for (int id = primera; id != -1; id = paginas.pagina(id).getNextPageId()) {
            total++;
        }

        return total;
    }

    private byte[] serializar() {

        ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        try {
            escribir(new DataOutputStream(bytes));
        } catch (IOException e) {
            throw new IllegalArgumentException("Hay un nombre demasiado largo", e);
        }

        return bytes.toByteArray();
    }

    private void escribir(DataOutputStream salida) throws IOException {

        salida.writeInt(libre);
        salida.writeInt(schemas.size());

        for (TableSchema schema : schemas.values()) {

            salida.writeUTF(schema.getTableName());
            escribirDueno(salida, schema.getDueno());
            salida.writeInt(schema.getFirstPageId());
            salida.writeInt(schema.getLastPageId());
            salida.writeInt(schema.getPaginas());
            salida.writeInt(schema.getColumnas().size());

            for (Column columna : schema.getColumnas()) {
                salida.writeUTF(columna.getNombre());
                salida.writeUTF(columna.getDeclaracion()
                        + (columna.getDefecto() == null ? "" : DEFECTO + columna.getDefecto()));
            }

            escribirEnteros(salida, List.copyOf(schema.getNoNulas()));
            salida.writeInt(schema.getIndices().size());

            for (Index indice : schema.getIndices()) {
                salida.writeUTF(indice.nombre() + ruta(indice.ruta()));
                salida.writeBoolean(indice.unico());
                salida.writeBoolean(indice.primario());
                escribirEnteros(salida, indice.columnas());
                salida.writeInt(indice.raiz());
            }

            salida.writeInt(schema.getForaneas().size());

            for (ForeignKey foranea : schema.getForaneas()) {
                escribirEnteros(salida, foranea.columnas());
                salida.writeUTF(foranea.tabla());
                escribirEnteros(salida, foranea.referencias());
                salida.writeBoolean(foranea.cascada());
            }
        }

        salida.writeInt(usuarios.size());

        for (User usuario : usuarios.values()) {

            salida.writeUTF(usuario.getNombre());
            salida.writeBoolean(usuario.isAdmin());
            salida.write(usuario.getCredencial().bytes());
            salida.writeInt(mascara(usuario.getCreacion()));
            salida.writeInt(usuario.getPrivilegios().size());

            for (Map.Entry<String, Set<Privilege>> privilegios : usuario.getPrivilegios().entrySet()) {
                salida.writeUTF(privilegios.getKey());
                salida.writeInt(mascara(privilegios.getValue()));
            }
        }

        salida.writeInt(duenos.size());

        for (Map.Entry<String, String> dueno : duenos.entrySet()) {
            salida.writeUTF(dueno.getKey());
            salida.writeUTF(dueno.getValue());
        }

        for (TableSchema schema : schemas.values()) {
            for (Check check : schema.getChecks()) {
                salida.writeUTF(schema.getTableName());
                salida.writeUTF(check.nombre());
                salida.writeUTF(check.expresion());
            }
        }
    }

    // Cada paso lleva delante una letra: t si es un nombre y n si es una posición
    private static String ruta(Index.Ruta ruta) {

        if (ruta == null) {
            return "";
        }

        StringBuilder texto = new StringBuilder(RUTA + ruta.tipo());
        ruta.pasos().forEach(paso -> texto.append(RUTA).append(paso instanceof String ? 't' : 'n').append(paso));

        return texto.toString();
    }

    private static Index.Ruta ruta(String[] partes) {

        if (partes.length == 1) {
            return null;
        }

        List<Object> pasos = new ArrayList<>();

        for (String paso : List.of(partes).subList(2, partes.length)) {
            pasos.add(paso.startsWith("t") ? paso.substring(1) : (Object) Integer.valueOf(paso.substring(1)));
        }

        return new Index.Ruta(pasos, partes[1]);
    }

    private void leer(DataInputStream entrada, int firma) throws IOException {

        libre = entrada.readInt();

        for (int t = entrada.readInt(); t > 0; t--) {

            String nombre = entrada.readUTF();
            String dueno = entrada.readUTF();
            int firstPageId = entrada.readInt();
            int lastPageId = entrada.readInt();
            int cantidad = firma == FIRMA ? entrada.readInt() : contar(firstPageId);
            List<Column> columnas = new ArrayList<>();

            for (int c = entrada.readInt(); c > 0; c--) {
                String columna = entrada.readUTF();
                String[] tipo = entrada.readUTF().split(DEFECTO, 2);
                columnas.add(new Column(columna, tipo[0], tipo.length == 1 ? null : tipo[1]));
            }

            TableSchema schema = new TableSchema(nombre, columnas, dueno.isEmpty() ? null : dueno);

            schema.setPaginas(firstPageId, lastPageId, cantidad);
            schema.getNoNulas().addAll(leerEnteros(entrada));

            for (int i = entrada.readInt(); i > 0; i--) {
                String[] partes = entrada.readUTF().split(RUTA, -1);
                schema.getIndices().add(new Index(
                        partes[0], entrada.readBoolean(), entrada.readBoolean(), leerEnteros(entrada),
                        firma == FIRMA ? entrada.readInt() : -1, ruta(partes)
                ));
            }

            for (int f = entrada.readInt(); f > 0; f--) {
                schema.getForaneas().add(new ForeignKey(
                        leerEnteros(entrada), entrada.readUTF(), leerEnteros(entrada), entrada.readBoolean()
                ));
            }

            schemas.put(nombre, schema);
        }

        for (int u = entrada.readInt(); u > 0; u--) {

            User usuario = new User(entrada.readUTF(), entrada.readBoolean());

            if (firma != FIRMA_V3) {
                usuario.setCredencial(Credencial.leer(entrada.readNBytes(Credencial.BYTES)));
            }

            usuario.getCreacion().addAll(desdeMascara(SystemPrivilege.class, entrada.readInt()));

            for (int p = entrada.readInt(); p > 0; p--) {
                String tabla = entrada.readUTF();
                usuario.conceder(desdeMascara(Privilege.class, entrada.readInt()), tabla);
            }

            usuarios.put(usuario.getNombre(), usuario);
        }

        for (int d = entrada.readInt(); d > 0; d--) {
            duenos.put(entrada.readUTF(), entrada.readUTF());
        }

        // Al final: las bases de antes de CHECK terminan aquí, y así vale el mismo formato
        while (entrada.available() > 0) {
            schemas.get(entrada.readUTF()).getChecks().add(new Check(entrada.readUTF(), entrada.readUTF()));
        }
    }

    private static void escribirDueno(DataOutputStream salida, String dueno) throws IOException {
        salida.writeUTF(dueno == null ? "" : dueno);
    }

    private static void escribirEnteros(DataOutputStream salida, List<Integer> enteros) throws IOException {

        salida.writeInt(enteros.size());

        for (int entero : enteros) {
            salida.writeInt(entero);
        }
    }

    private static List<Integer> leerEnteros(DataInputStream entrada) throws IOException {

        List<Integer> enteros = new ArrayList<>();

        for (int n = entrada.readInt(); n > 0; n--) {
            enteros.add(entrada.readInt());
        }

        return enteros;
    }

    private static int mascara(Set<? extends Enum<?>> valores) {

        int mascara = 0;

        for (Enum<?> valor : valores) {
            mascara |= 1 << valor.ordinal();
        }

        return mascara;
    }

    private static <E extends Enum<E>> Set<E> desdeMascara(Class<E> tipo, int mascara) {
        Set<E> valores = EnumSet.allOf(tipo);
        valores.removeIf(v -> (mascara & 1 << v.ordinal()) == 0);
        return valores;
    }

    // Formato de una sola página, sin dueños, índices ni claves
    private void cargarVersionAnterior(ByteBuffer entrada) {

        for (int t = entrada.getInt(); t > 0; t--) {

            String nombre = leerTexto(entrada);
            int firstPageId = entrada.getInt();
            int lastPageId = entrada.getInt();
            List<Column> columnas = new ArrayList<>();

            for (int c = entrada.getInt(); c > 0; c--) {
                columnas.add(new Column(leerTexto(entrada), leerTexto(entrada)));
            }

            TableSchema schema = new TableSchema(nombre, columnas, null);
            schema.setPaginas(firstPageId, lastPageId, contar(firstPageId));
            schemas.put(nombre, schema);
        }

        // Las bases anteriores a los usuarios tienen ceros aquí
        for (int u = entrada.remaining() < 4 ? 0 : entrada.getInt(); u > 0; u--) {

            User usuario = new User(leerTexto(entrada), entrada.get() == 1);

            for (int p = entrada.getInt(); p > 0; p--) {
                String tabla = leerTexto(entrada);
                usuario.conceder(desdeMascara(Privilege.class, entrada.getInt()), tabla);
            }

            usuarios.put(usuario.getNombre(), usuario);
        }
    }

    private static String leerTexto(ByteBuffer entrada) {
        byte[] bytes = new byte[entrada.getInt()];
        entrada.get(bytes);
        return new String(bytes, StandardCharsets.UTF_8);
    }
}
