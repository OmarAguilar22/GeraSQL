package com.gerasql.storage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

// Lo que una transacción bloqueó, y las filas que cambió: si otra confirma antes en las mismas páginas,
// se vuelven a cambiar sobre lo último confirmado. Solo la usa quien tiene el turno de escribir
public final class Transaccion {

    // Con más filas pasa a ser la única que escribe. Se puede cambiar en las pruebas
    static int maxCambios = 1000;

    // Hay que esperar a que terminen estas, deshacer la instrucción y volver a ejecutarla
    public static final class Ocupado extends RuntimeException {

        private final Set<Transaccion> titulares;

        public Ocupado(Set<Transaccion> titulares) {
            super("Otra transacción está usando esos datos", null, false, false);
            this.titulares = titulares;
        }

        public Set<Transaccion> getTitulares() {
            return titulares;
        }
    }

    record Lugar(int pageId, int slot) {

        static Lugar de(StorageEngine.Ubicacion ubicacion) {
            return new Lugar(ubicacion.pageId(), ubicacion.slot());
        }
    }

    // confirmada es la fila que ven los demás; null si la insertó esta transacción
    record Cambio(String tabla, StorageEngine.Ubicacion confirmada, List<Object> valores) {
    }

    private final Bloqueos bloqueos;

    // Una instrucción suelta confirma antes de soltar el turno: le basta con respetar los bloqueos de las demás
    private final boolean suelta;

    // Por el lugar que ocupan ahora
    private Map<Lugar, Cambio> cambiadas = new LinkedHashMap<>();

    // Por el lugar en que las ven los demás
    private Map<Lugar, Cambio> borradas = new LinkedHashMap<>();

    private Map<Lugar, Cambio> cambiadasAntes;
    private Map<Lugar, Cambio> borradasAntes;

    final Set<Object> recursos = new HashSet<>();

    // Mientras dure nadie más escribe: no hace falta bloquear ni anotar nada
    private boolean exclusiva;
    private boolean necesitaExclusiva;

    // Las que deben terminar antes de que esta siga
    volatile Set<Transaccion> espera = Set.of();

    private boolean terminada;

    private final long inicio = System.nanoTime();
    private volatile boolean vencida;

    public Transaccion(Bloqueos bloqueos, boolean suelta) {
        this.bloqueos = bloqueos;
        this.suelta = suelta;
    }

    public boolean isExclusiva() {
        return exclusiva;
    }

    public boolean isNecesitaExclusiva() {
        return necesitaExclusiva;
    }

    // Otra sesión la está esperando. Si lleva demasiado tiempo abierta, no podrá seguir
    public void esperada() {
        if (System.nanoTime() - inicio > bloqueos.maximo) {
            vencida = true;
        }
    }

    public boolean isVencida() {
        return vencida;
    }

    // Ni cambió ni tiene bloqueado nada
    public boolean isVacia() {
        return recursos.isEmpty() && cambiadas.isEmpty() && borradas.isEmpty() && !exclusiva && !necesitaExclusiva;
    }

    // Quien llama conserva el turno hasta que termine
    public void hacerExclusiva() {
        exclusiva = true;
        cambiadas.clear();
        borradas.clear();
    }

    public void marcar() {
        cambiadasAntes = new LinkedHashMap<>(cambiadas);
        borradasAntes = new LinkedHashMap<>(borradas);
    }

    public void volverAMarca() {
        cambiadas = cambiadasAntes;
        borradas = borradasAntes;
    }

    // Una transacción puede leer lo que otra bloqueó, pero no cambiarlo. Varias pueden compartir un recurso
    void bloquear(Object recurso, boolean compartido) {
        if (!exclusiva) {
            bloqueos.tomar(this, recurso, compartido, !suelta);
        }
    }

    // Un candado de aplicación. Cada uno tiene su Transaccion: así quien lo espera sigue en cuanto se suelta
    public void tomarCandado(long clave) {
        bloqueos.tomar(this, "candado " + clave, false, true);
    }

    // Como bloquearFila, sin quedarse con ella
    void comprobarFila(StorageEngine.Ubicacion ubicacion) {
        if (!exclusiva && !cambiadas.containsKey(Lugar.de(ubicacion))) {
            bloqueos.tomar(this, Lugar.de(ubicacion), false, false);
        }
    }

    // Las filas que insertó esta transacción no las ve nadie más
    void bloquearFila(StorageEngine.Ubicacion ubicacion) {
        if (!cambiadas.containsKey(Lugar.de(ubicacion))) {
            bloquear(Lugar.de(ubicacion), false);
        }
    }

    // vieja es null si es una fila nueva, y nueva si se borró
    void anotar(String tabla, StorageEngine.Ubicacion vieja, StorageEngine.Ubicacion nueva) {

        if (suelta || exclusiva) {
            return;
        }

        Cambio previo = vieja == null ? null : cambiadas.remove(Lugar.de(vieja));
        StorageEngine.Ubicacion confirmada = previo == null ? vieja : previo.confirmada();

        if (nueva != null) {
            cambiadas.put(Lugar.de(nueva), new Cambio(tabla, confirmada, nueva.fila().getValores()));
        } else if (confirmada != null) {
            borradas.put(Lugar.de(confirmada), new Cambio(tabla, confirmada, null));
        }

        if (cambiadas.size() + borradas.size() > maxCambios) {
            necesitaExclusiva = true;
            throw new Ocupado(bloqueos.otras(this));
        }
    }

    // Devuelve lo anotado y lo olvida: al volver a hacerlo se anota otra vez
    List<Cambio> sacarCambios() {

        List<Cambio> cambios = new ArrayList<>(borradas.values());
        cambios.addAll(cambiadas.values());
        cambiadas.clear();
        borradas.clear();

        return cambios;
    }

    // Las transacciones que escriben, y qué tiene bloqueado cada una
    public static final class Bloqueos {

        private record Bloqueo(Set<Transaccion> titulares, boolean compartido) {
        }

        // Cuánto puede durar una transacción que hace esperar a otras, en nanosegundos
        private volatile long maximo = Duration.ofMinutes(10).toNanos();

        public void setMaximo(Duration maximo) {
            this.maximo = maximo.toNanos();
        }

        private final Map<Object, Bloqueo> tomados = new HashMap<>();
        private final Set<Transaccion> abiertas = new HashSet<>();

        // Espera a ser la única: las que empiezan van después. null si no hay
        private Transaccion puerta;

        public void abrir(Transaccion transaccion) {

            if (puerta != null) {
                throw new Ocupado(Set.of(puerta));
            }

            abiertas.add(transaccion);
        }

        // Lanza Ocupado si hay otras escribiendo
        public void exigirSolo(Transaccion transaccion) {

            Set<Transaccion> otras = otras(transaccion);

            if (!otras.isEmpty()) {
                if (puerta == null) {
                    puerta = new Transaccion(this, true);
                }
                throw new Ocupado(otras);
            }
        }

        private Set<Transaccion> otras(Transaccion transaccion) {
            Set<Transaccion> otras = new HashSet<>(abiertas);
            otras.remove(transaccion);
            return otras;
        }

        // Ya no espera, lo haya conseguido o no
        public synchronized void quitarPuerta() {
            if (puerta != null) {
                puerta.terminada = true;
                puerta = null;
                notifyAll();
            }
        }

        private void tomar(Transaccion quien, Object recurso, boolean compartido, boolean anotar) {

            Bloqueo actual = tomados.get(recurso);

            if (actual == null) {
                if (anotar) {
                    tomados.put(recurso, new Bloqueo(new HashSet<>(Set.of(quien)), compartido));
                    quien.recursos.add(recurso);
                }
                return;
            }

            Set<Transaccion> otros = new HashSet<>(actual.titulares());
            otros.remove(quien);

            if (!otros.isEmpty() && !(compartido && actual.compartido())) {
                throw new Ocupado(otros);
            }

            if (anotar) {
                actual.titulares().add(quien);
                quien.recursos.add(recurso);
                tomados.put(recurso, new Bloqueo(actual.titulares(), compartido && actual.compartido()));
            }
        }

        public synchronized void terminar(Transaccion transaccion) {

            for (Object recurso : transaccion.recursos) {

                Set<Transaccion> titulares = tomados.get(recurso).titulares();
                titulares.remove(transaccion);

                if (titulares.isEmpty()) {
                    tomados.remove(recurso);
                }
            }

            transaccion.recursos.clear();
            abiertas.remove(transaccion);
            transaccion.terminada = true;
            notifyAll();
        }

        // true si alguna de ellas espera, directa o indirectamente, a quien: nunca terminarían
        public boolean seBloquean(Transaccion quien, Collection<Transaccion> titulares) {

            Set<Transaccion> vistas = new HashSet<>();
            List<Transaccion> pendientes = new ArrayList<>(titulares);

            while (!pendientes.isEmpty()) {

                Transaccion actual = pendientes.removeLast();

                if (actual == quien) {
                    return true;
                }

                if (vistas.add(actual)) {
                    pendientes.addAll(actual.espera);
                }
            }

            return false;
        }

        // Hay que llamarlo con el turno, y luego a esperar sin él
        public void anotarEspera(Transaccion quien, Set<Transaccion> titulares) {
            quien.espera = titulares;
        }

        // Hasta que termine alguna o pase el momento. false si se acabó el tiempo
        public synchronized boolean esperar(Set<Transaccion> titulares, long momento) throws InterruptedException {

            while (!titulares.isEmpty() && titulares.stream().noneMatch(t -> t.terminada)) {

                long falta = (momento - System.nanoTime()) / 1_000_000;

                if (falta <= 0) {
                    return false;
                }

                wait(falta);
            }

            return true;
        }
    }
}
