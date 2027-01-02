<p align="center">
  <img src="logo/gerasql.png" alt="GeraSQL logo" width="280">
</p>

<p align="center"><b>English</b> · <a href="README.es.md">Español</a></p>

# GeraSQL

A SQL database engine written in Java 21, with no dependencies. It is meant for small projects: it runs as a local file, inside your Java program, or as a server for several computers.

- **Always encrypted:** every page of the file uses AES-256-GCM.
- **Transactions:** `BEGIN`, `COMMIT` and `ROLLBACK`, with crash recovery. Several can write at the same time, and reads never wait for writes.
- **SQL:** inner, left, right and full joins, `WITH`, window functions, `ON CONFLICT`, `RETURNING`, subqueries, indexes, foreign keys, functions, procedures, packages, anonymous blocks, triggers, scheduled jobs and schemas.
- **Types:** `DECIMAL`, `JSON`, `UUID`, `BLOB`, dates with time zones, and text in any language.
- **Users and permissions** per table and per kind of object.
- **Server:** read-only replicas to share out queries and an optional PostgreSQL protocol.

The console and its error messages are in Spanish.

The `master` branch is always the stable version. To download it:

```
git clone https://github.com/OmarAguilar22/GeraSQL.git
```

Want to learn how a database is built? Read **[How GeraSQL works inside](docs/how-it-works.md)**.

## Contents

- [Installation](#installation)
- [Getting started](#getting-started)
- [SQL guide](#sql-guide)
- [Stored programs](#stored-programs)
- [Users and permissions](#users-and-permissions)
- [Encryption](#encryption)
- [Query log](#query-log)
- [Backups](#backups)
- [Connecting from another computer](#connecting-from-another-computer)
- [Copies on other servers](#copies-on-other-servers)
- [Programs made for PostgreSQL](#programs-made-for-postgresql)
- [Using it from Java](#using-it-from-java)
- [Using it from other languages](#using-it-from-other-languages)
- [Limits](#limits)
- [Development](#development)

## Installation

Build it first. You need JDK 21 and Maven:

```
mvn package
```

This creates `target/gerasql-1.0-SNAPSHOT.jar`.

### Windows

```
powershell -ExecutionPolicy Bypass -File servidor\instalar.ps1
```

Creates `GeraSQL.exe` and its Start menu entry. It does not need administrator rights. The database is stored in `C:\ProgramData\GeraSQL\datos`, a folder that only your user and administrators can open. To update, run it again: it does not touch your data.

### Linux, as a service

It needs systemd and Java 21. Copy the jar, `servidor/instalar.sh` and `servidor/gerasql.png` to the server, all three in the same folder:

```
sudo bash instalar.sh gerasql-1.0-SNAPSHOT.jar
sudo bash instalar.sh gerasql-1.0-SNAPSHOT.jar 192.168.0.10:5454
```

The first form only accepts connections from the same computer; the second one also accepts them over the network, on that IP and port. The first time, it asks for the administrator's user name and password.

To log in from that computer:

```
sudo usermod -aG gerasql YOUR_USER
gerasql
```

After `usermod` you have to log out and back in.

### With Docker, for development

You don't need Java or Maven. Create a `.env` file in the project folder with the administrator's password, at least 12 characters long:

```
GERASQL_PASSWORD='your password'
```

And start the server:

```
docker compose up -d
docker compose logs gerasql
docker compose exec gerasql cat /var/lib/gerasql/llave/llave.red
```

The second command shows the fingerprint and the third one, the network key: that is what the connectors ask for, along with the user `admin` and its password. The server listens on `127.0.0.1:5454`, only for this computer.

To open the console:

```
docker compose exec gerasql gerasql
```

- `GERASQL_USUARIO` and `GERASQL_PUERTO`, also in `.env`, change the user and the port. The user and password are only used the first time, when the database is created.
- **Startup files:** the `.sql` files of a folder mounted at `/inicio.d` run, sorted by name, when the database is created. If one fails, the container does not start: fix it and delete the database with `docker compose down -v`.
- **For other containers,** the server writes `HUELLA` (fingerprint) and `CLAVE_DE_RED` (network key) to `/conexion/red.env`. Mount a volume at `/conexion` and share it with them, read-only. Whoever reads it still needs a user and its password.
- `docker compose up -d --build` updates the server after changing the code.
- `docker compose down` keeps the data. **`docker compose down -v` deletes it**, along with the key.
- It is meant for development: the data and the key are in the same volume, and the password is in `.env`.

### The console

The `gerasql` command is the client, like `psql` in PostgreSQL. The Linux installer creates it; `gerasql-cliente`, its previous name, still works.

```
gerasql                                              # the server on this computer
gerasql -h 192.168.0.10 -p 5454 -U ana               # another server
gerasql -U ana -c "SELECT * FROM pedidos"            # runs one query and exits
```

| Option | What it sets | If missing |
|---|---|---|
| `-h` | IP or name of the server | `127.0.0.1` if you give `-p`; otherwise, this computer's socket |
| `-p` | Port | `5454` |
| `-U` | User | It asks |
| `-c` | One statement, `EXPORT DATABASE` included | Opens the console |

Without installing, the same options go after `java -jar gerasql-1.0-SNAPSHOT.jar`.

**A `.sql` file** runs with `gerasql -U ana < file.sql`. Each statement goes on one line, and a program ends with a `/` line. If one fails, it continues with the rest and exits with code 1.

**In a script**, keep the password in the `GERASQL_CLIENTE_PASSWORD` variable and give `-U`. The result goes to standard output and errors to standard error, with exit code 1:

```
gerasql -U ana -c "SELECT * FROM pedidos" > pedidos.txt
```

- The password cannot be given as an option: other users of the computer would see it. The same goes for the text of `-c`, so don't put secret data there.
- The first time you connect to a server over the network, do it without `-c`, to check its fingerprint and save the network key.

### Where everything is stored

The paths follow the usual MariaDB and MySQL layout:

| What | Linux | Windows |
|---|---|---|
| Data | `/var/lib/gerasql/datos` | `C:\ProgramData\GeraSQL\datos` |
| Server key, certificate and network key | `/var/lib/gerasql/llave` | *(server mode only)* |
| Program | `/opt/gerasql` | `%LOCALAPPDATA%\Programs\GeraSQL` |
| Local socket | `/run/gerasql/socket` | |
| Log | `journalctl -u gerasql` | |

On Linux, only root and the `gerasql` user, which cannot log in, can read the data and the key. Do not keep backups of the database next to backups of the key: anyone who has both can read the data.

### Without installing

```
java -jar target/gerasql-1.0-SNAPSHOT.jar
```

Opens or creates `gerasql.db` in the current folder.

| Option | What it does |
|---|---|
| *(none)* | Opens `gerasql.db` in the current folder |
| `--conectar SOCKET` or `--conectar IP:PORT` | Connects to a server. Accepts the [console options](#the-console) |
| `--preparar DATABASE KEY` | Prepares a database for the server |
| `--servidor DATABASE KEY SOCKET [IP:PORT]` | Starts the server |
| `--jobs` | Runs the pending jobs and exits |

## Getting started

The first time, you create the administrator. The password must have at least 12 characters. **If every administrator password is lost, the data cannot be recovered.**

In the console:

- Each statement goes on one line.
- Functions, procedures, packages, triggers and blocks can span several lines. End them with `/` on its own line.
- `.exit` quits.

```sql
CREATE TABLE clientes (id INT PRIMARY KEY, nombre TEXT NOT NULL, alta DATE);
INSERT INTO clientes VALUES (1, 'José Muñoz', '2024-05-10');
INSERT INTO clientes VALUES (2, 'Ana O''Hara', CURRENT_DATE);
SELECT nombre, alta FROM clientes WHERE id = 1;
```

To write a quote inside a text, double it.

## SQL guide

### Types

| Type | Also | Contents |
|---|---|---|
| `INT` | `INTEGER` | 32-bit integer |
| `BIGINT` | `INT8` | 64-bit integer: up to 9,223,372,036,854,775,807 |
| `DECIMAL(p,s)` | `NUMERIC` | Exact, up to 38 digits. Use it for money |
| `FLOAT` | `DOUBLE`, `REAL` | Approximate, 64-bit |
| `TEXT` | `VARCHAR` | Unicode text |
| `VARCHAR(n)` | | Text of up to `n` characters. Anything longer is an error |
| `BOOLEAN` | `BOOL` | `TRUE` or `FALSE` |
| `DATE` | | `'2024-05-10'` |
| `TIMESTAMP` | | Date and time without a zone. `CURRENT_TIMESTAMP` is stored as the session's local time |
| `TIMESTAMPTZ` | `TIMESTAMP WITH TIME ZONE` | Exact moment, shown in the session's time zone |
| `SERIAL`, `BIGSERIAL` | | `INT` or `BIGINT` that [increases by itself](#automatic-identifiers-and-default-values) |
| `UUID` | | `GEN_RANDOM_UUID()` creates one |
| `JSON` | `JSONB` | Validated when stored |
| `BLOB` | `BYTEA` | Bytes: `X'00ff'` |

A value can take up to 16 MB. `CAST(value AS TYPE)` converts between types. A text such as `'89.50'` can be stored in a `DECIMAL` without `CAST`: that is how the connectors deliver it.

### Tables, keys and indexes

```sql
CREATE TABLE pedidos (id INT PRIMARY KEY, cliente INT REFERENCES clientes(id) ON DELETE CASCADE, total DECIMAL(10,2), datos JSON);
CREATE INDEX por_total ON pedidos (total);
CREATE UNIQUE INDEX por_nombre ON clientes (nombre);
INSERT INTO pedidos VALUES (10, 1, 199.90, '{"envio": "urgente", "articulos": ["libro", "taza"]}');
INSERT INTO pedidos (id, total) VALUES (11, 45);
UPDATE pedidos SET total = total * 1.16 WHERE id = 11;
DELETE FROM pedidos WHERE total < 1;
```

To add keys to an existing table, use `ALTER TABLE t ADD PRIMARY KEY (column)` and `ALTER TABLE t ADD FOREIGN KEY (column) REFERENCES other (column)`.

`CHECK` rejects rows that do not meet a condition:

```sql
CREATE TABLE articulos (nombre TEXT, precio DECIMAL(10,2) CHECK (precio >= 0), hay INT);
ALTER TABLE articulos ADD CONSTRAINT tope CHECK (hay BETWEEN 0 AND 100);
ALTER TABLE articulos DROP CONSTRAINT tope;
```

- It accepts columns of the same table, values and system functions. If the result is `NULL`, the row is accepted.
- Without a name it is called `CHECK_1`, `CHECK_2`... `SHOW CHECKS` lists them.
- To rename or drop a column used by a `CHECK`, drop the `CHECK` first.

You can also add and remove columns:

```sql
ALTER TABLE clientes ADD COLUMN puntos BIGINT NOT NULL DEFAULT 0;
ALTER TABLE clientes ADD COLUMN IF NOT EXISTS nota TEXT;
ALTER TABLE clientes DROP COLUMN nota;
```

- The new column goes at the end and accepts the same as in `CREATE TABLE`: `DEFAULT`, `NOT NULL`, `UNIQUE`, `REFERENCES`, `SERIAL`...
- Without `DEFAULT` it is immediate, even on a huge table: existing rows get `NULL`. With `DEFAULT`, every row is rewritten.
- `NOT NULL` without `DEFAULT` fails if the table already has rows.
- `DROP COLUMN` rewrites the table and also removes the indexes and foreign keys of that column. It fails if another table points to it. It does not check views, functions or triggers: the ones that use it will fail when they run.
- A foreign key can join `INT` with `BIGINT`.

And you can change the existing ones:

```sql
ALTER TABLE clientes ALTER COLUMN id TYPE BIGINT;
ALTER TABLE clientes ALTER COLUMN puntos SET DEFAULT 10;
ALTER TABLE clientes ALTER COLUMN puntos DROP DEFAULT;
ALTER TABLE clientes RENAME COLUMN puntos TO saldo;
```

- `TYPE` converts each value as `CAST` would. If one cannot be converted or does not fit, the table stays as it was.
- When you change a `SERIAL` to `BIGINT`, it becomes a `BIGSERIAL`. The columns that point to it can stay as `INT`, but change them too if you will go over 2,147,483,647.
- `RENAME` does not change views, functions or triggers. When you rename a `SERIAL` column, its sequence is renamed too.
- `DROP DEFAULT` on a `SERIAL` column deletes its sequence: it becomes a normal integer.

### Automatic identifiers and default values

```sql
CREATE TABLE productos (id SERIAL PRIMARY KEY, nombre TEXT NOT NULL, activo BOOLEAN DEFAULT TRUE);
INSERT INTO productos (nombre) VALUES ('Lápiz');
INSERT INTO productos (nombre) VALUES ('Goma'), ('Regla');
CREATE TABLE sesiones (id UUID PRIMARY KEY DEFAULT GEN_RANDOM_UUID(), producto INT REFERENCES productos(id), creada TIMESTAMPTZ DEFAULT NOW());
INSERT INTO sesiones (producto) VALUES (1);
SELECT * FROM sesiones;
CREATE SEQUENCE folio START WITH 1000;
CREATE SEQUENCE bloques INCREMENT BY 50;
SELECT NEXTVAL('folio');
ALTER SEQUENCE folio RESTART WITH 5000;
ALTER TABLE productos ALTER COLUMN activo SET NOT NULL;
```

**Always name the columns when you insert.** The ones you leave out take their default value. With several rows in one `VALUES`, all of them are saved, or none.

| Option | What it does |
|---|---|
| `SERIAL`, `BIGSERIAL` | Integer that increases by itself: 1, 2, 3... Includes `NOT NULL`, but not `PRIMARY KEY` |
| `DEFAULT value` | Value used when the column is not named. Accepts values, arithmetic and system functions |
| `NOT NULL` | Rejects `NULL`. Add or remove it later with `ALTER COLUMN c SET NOT NULL` or `DROP NOT NULL` |
| `CREATE SEQUENCE` | Independent counter. `NEXTVAL('name')` gives the next number. It advances one by one, or by what `INCREMENT BY` says |

- A `SERIAL` column uses the sequence `TABLE_COLUMN_SEQ`, which is dropped with the table or the column. If you insert the numbers yourself, adjust it afterwards with `ALTER SEQUENCE ... RESTART WITH`.
- There can be gaps: a number taken in a transaction is not returned on `ROLLBACK`, as in PostgreSQL.
- To know the number before inserting, ask for it with `SELECT NEXTVAL('productos_id_seq')` and insert it yourself.
- Only the owner of a sequence or an administrator can use `NEXTVAL`. Inserting into the table does not need that permission.
- `SERIAL` is set when you create the table or add the column, not on an existing one. `DEFAULT` can be [changed later](#tables-keys-and-indexes).
- Sequences are 64-bit, and `NEXTVAL` returns a `BIGINT`. A `SERIAL` column runs out at 2,147,483,647: if you expect more rows, use `BIGSERIAL`.

### Inserting and updating with a query

```sql
CREATE TABLE archivo (id INT PRIMARY KEY, nombre VARCHAR(50));
INSERT INTO archivo (id, nombre) SELECT id, nombre FROM productos WHERE activo = TRUE;
UPDATE archivo SET nombre = (SELECT UPPER(p.nombre) FROM productos p WHERE p.id = archivo.id) WHERE id IN (SELECT id FROM productos);
```

- **`INSERT`** adds every row of the `SELECT`, or none.
- **`UPDATE`** accepts a `SELECT` in parentheses in `SET` and in `WHERE`. In `SET` it must return a single column and at most one row. If it finds none, it stores `NULL`: the `WHERE` in the example prevents that.
- You need `SELECT` permission on the tables that are read.

### Getting back the rows that change

```sql
INSERT INTO clientes (nombre) VALUES ('Ana'), ('Luis') RETURNING id;
UPDATE productos SET precio = precio * 2 WHERE id = 1 RETURNING id, precio;
DELETE FROM pedidos WHERE id = 10 RETURNING *;
```

- In `INSERT` and `UPDATE`, `RETURNING` gives back each row as it was stored, with its `id` and whatever triggers changed. In `DELETE`, the row that was there. `RETURNING *` gives all the columns.
- You need `SELECT` permission on the table.
- It cannot be used inside a program.

### Dropping tables

- `DROP TABLE IF EXISTS name` does not fail if the table does not exist. It also works with `DROP SEQUENCE`.
- `DROP TABLE name CASCADE` also removes the foreign keys of other tables that point to it. The rows of those tables stay. You must own all of them.

### Listing the tables

`SHOW COLUMNS` shows the columns of every table you can read: type, whether they accept `NULL`, default value and position in the primary key. `SHOW INDEXES` and `SHOW FOREIGN KEYS` show the indexes and foreign keys of those tables; `SHOW CHECKS`, their conditions, and `SHOW SEQUENCES`, the sequences you can use.

### Schemas

```sql
CREATE SCHEMA ventas;
CREATE TABLE ventas.facturas (id INT PRIMARY KEY, cliente INT REFERENCES clientes(id), total DECIMAL(10,2));
INSERT INTO ventas.facturas VALUES (1, 1, 250);
SELECT c.nombre, facturas.total FROM ventas.facturas JOIN clientes c ON c.id = facturas.cliente;
```

A schema groups tables. Inside a query, `ventas.facturas` can also be called `facturas`. Tables without a schema are in `public`.

`CREATE SCHEMA ventas AUTHORIZATION ana` gives it to a user, who can then create tables in it. Only an administrator can create or drop schemas, and a schema must be empty to be dropped. Functions and procedures are grouped in [packages](#packages).

### Queries

```sql
SELECT c.nombre, COUNT(p.id) AS pedidos, SUM(p.total) AS total FROM clientes c LEFT JOIN pedidos p ON p.cliente = c.id GROUP BY c.nombre HAVING COUNT(*) > 0 ORDER BY c.nombre LIMIT 10 OFFSET 0;
SELECT c.nombre, p.id FROM clientes c FULL JOIN pedidos p ON p.cliente = c.id;
SELECT nombre FROM clientes WHERE id IN (SELECT cliente FROM pedidos WHERE total > 100);
SELECT nombre FROM clientes c WHERE NOT EXISTS (SELECT id FROM pedidos p WHERE p.cliente = c.id);
SELECT nombre FROM clientes WHERE nombre LIKE 'Jos%' ORDER BY nombre COLLATE 'es';
SELECT nombre, CASE WHEN precio >= 1000 THEN 'caro' ELSE 'barato' END AS gama FROM productos WHERE precio BETWEEN 10 AND 5000;
SELECT DISTINCT cliente FROM pedidos ORDER BY cliente;
SELECT COUNT(DISTINCT cliente) FROM pedidos;
SELECT nombre FROM clientes UNION SELECT nombre FROM productos ORDER BY nombre LIMIT 10;
EXPLAIN SELECT * FROM pedidos WHERE id = 10;
```

- `JOIN`, `LEFT JOIN`, `RIGHT JOIN`, `FULL JOIN` and `CROSS JOIN`. `FROM a, b` is the same as `a CROSS JOIN b`: it joins each row with all the others.
- In `LIKE`, `%` is any text and `_` is one character. A `\` before them removes that meaning, or another character if you say so: `LIKE '50!%' ESCAPE '!'`. It is case and accent sensitive.
- `BETWEEN` includes both ends.
- **`CASE`** also accepts `CASE column WHEN value THEN ...`. Without `ELSE`, anything that doesn't match gives `NULL`. All branches must give the same type, or numbers.
- **`DISTINCT`** removes repeated rows. With it, `ORDER BY` can only use what is in the `SELECT`. It also works in `COUNT`, `SUM` and `AVG`.
- **`UNION`** joins several `SELECT`s and removes repeated rows; `UNION ALL` keeps them. They must have the same columns, with compatible types. Names come from the first one, and `ORDER BY` and `LIMIT` apply to the whole. To apply them to just one, put it in parentheses: `(SELECT ... LIMIT 5) UNION (SELECT ... LIMIT 5)`.
- `COLLATE 'es'` sorts by the rules of a language.
- `EXPLAIN` shows how rows will be found and which indexes are used.
- Division between integers is integer division: `7 / 2` is 3 and `7 / 2.0` is 3.5.

### Advanced queries

```sql
WITH RECURSIVE equipo AS (
    SELECT id, nombre, 0 AS nivel FROM empleados WHERE jefe IS NULL
    UNION ALL
    SELECT e.id, e.nombre, q.nivel + 1 FROM empleados e JOIN equipo q ON e.jefe = q.id
)
SELECT * FROM equipo ORDER BY nivel;

SELECT c.nombre, u.total
FROM clientes c
CROSS JOIN LATERAL (SELECT total FROM pedidos WHERE cliente = c.id ORDER BY id DESC LIMIT 3) AS u;

SELECT nombre, ROW_NUMBER() OVER (PARTITION BY ciudad ORDER BY total DESC) AS puesto FROM ventas;

INSERT INTO visitas (pagina, n) VALUES ('inicio', 1)
ON CONFLICT (pagina) DO UPDATE SET n = visitas.n + EXCLUDED.n;

SELECT TO_CHAR(DATE_TRUNC('month', fecha), 'YYYY-MM') AS mes, STRING_AGG(nombre, ', ' ORDER BY nombre)
FROM ventas GROUP BY DATE_TRUNC('month', fecha);
```

- **Subqueries in `FROM`:** they need a name. With `LATERAL` they see the tables that come before them.
- **`WITH`:** each query is computed once even if used several times, and sees the previous ones. With `RECURSIVE` it uses itself, up to 1,000,000 rows. With `UNION` instead of `UNION ALL`, a cycle ends.
- **`OVER`:** supports `ROW_NUMBER`, `RANK`, `DENSE_RANK`, `LAG`, `LEAD`, `FIRST_VALUE`, `LAST_VALUE` and the aggregates, but not `ROWS BETWEEN`. To filter by its result, put it in a subquery.
- **`ON CONFLICT`:** `DO NOTHING` does not need columns. `DO UPDATE` needs the `SELECT` and `UPDATE` privileges.
- **`ILIKE`** is `LIKE` ignoring case. It does not use indexes.
- **`value::TYPE`** is `CAST(value AS TYPE)`.
- **`TO_CHAR`** uses PostgreSQL patterns for dates and numbers.
- **Sharing work between programs:** `SELECT ... LIMIT 1 FOR UPDATE SKIP LOCKED` takes the first row nobody has locked. With `NOWAIT` it fails instead of waiting.
- **Numbered locks:** `pg_advisory_lock(7)`, `pg_try_advisory_lock(7)` and `pg_advisory_unlock(7)`, and the `xact` ones, released when the transaction ends.

### Dates and time zones

```sql
SET TIME ZONE 'America/Mexico_City';
SELECT NOW(), CURRENT_DATE, CURRENT_DATE + 30;
SELECT DATE '2024-12-31' - DATE '2024-01-01';
SELECT NOW() AT TIME ZONE 'Asia/Tokyo';
```

The zone is set per session. By default it is the one of the computer that holds the database.

### JSON

```sql
SELECT datos ->> 'envio', datos -> 'articulos' ->> 0 FROM pedidos WHERE id = 10;
```

`->` returns JSON and `->>` returns text. List positions start at 0.

To search quickly by a field, create an index on it:

```sql
CREATE INDEX por_email ON pedidos (datos ->> 'email');
CREATE INDEX por_edad ON pedidos (CAST(datos ->> 'edad' AS INT));
SELECT id FROM pedidos WHERE datos ->> 'email' = 'ana@example.com';
```

The query must use the same expression as the index, with the same `CAST` if it has one. It can also be `UNIQUE`. Rows without the field count as `NULL`.

### Built-in functions

| Function | Result |
|---|---|
| `COUNT`, `SUM`, `AVG`, `MIN`, `MAX` | Aggregates |
| `STRING_AGG(t, separator)` | Joins texts from several rows into one; accepts `ORDER BY` |
| `UPPER(t)`, `LOWER(t)`, `UNACCENT(t)` | Upper case, lower case and text without accents |
| `TRIM(t)`, `LTRIM(t)`, `RTRIM(t)` | Remove the spaces on both sides, at the start or at the end |
| `SUBSTRING(t, start, length)` | Part of a text. The first letter is 1; without `length`, up to the end |
| `LOCATE(wanted, t)` | The letter where a text starts inside another, or 0 if it is not there |
| `COALESCE(a, b, ...)` | The first one that is not `NULL` |
| `NULLIF(a, b)` | `NULL` if they are equal; otherwise, `a` |
| `ABS(n)`, `MOD(a, b)` | Value without its sign and remainder of the division |
| `LENGTH(v)` | Characters in a text or bytes in a `BLOB` |
| `NOW()`, `CURRENT_TIMESTAMP`, `CURRENT_DATE` | Current moment and date |
| `TO_CHAR(value, pattern)`, `DATE_TRUNC(field, date)` | Format dates and numbers, and truncate a date |
| `GEN_RANDOM_UUID()` | A new `UUID` |
| `GEN_KEY_PAIR()`, `ENCRYPT(t, public)`, `DECRYPT(b, private)` | [Value encryption](#encrypting-a-value) |

### Transactions

```sql
BEGIN;
UPDATE pedidos SET total = 0 WHERE id = 11;
ROLLBACK;
```

`COMMIT` saves the changes. Without `BEGIN`, each statement is its own transaction.

Several transactions can write at the same time if they change different rows:

- **Same row or same unique key:** the second one waits for the first to finish, up to 10 seconds. Then it continues with the committed value.
- **Long transactions:** if one has been open for more than 10 minutes and another is waiting for it, its next statement fails and everything is rolled back. While nobody waits for it, it can last as long as needed.
- **Two that wait for each other:** this is detected at once. One is rolled back with an error and the other continues. Retry the one that failed.
- **What you see:** each statement sees what was committed up to that moment, plus your own changes. This is the `READ COMMITTED` level, the default in PostgreSQL.

If you read a value to change it later, lock the row with `FOR UPDATE`. Nobody can change it between the two statements:

```sql
BEGIN;
SELECT total FROM pedidos WHERE id = 11 FOR UPDATE;
UPDATE pedidos SET total = 90 WHERE id = 11;
COMMIT;
```

`FOR UPDATE` does not allow `DISTINCT`, `GROUP BY` or `UNION`, and needs the `UPDATE` permission. With a `JOIN` it locks the rows of every table, and each one must have a primary key. With `LIMIT` it locks every row that matches the `WHERE`.

Creating or changing tables, users or programs waits until no other transaction is writing. If you do it inside a transaction, the others cannot write until it ends. The same happens with one that changes more than 1000 rows.

## Stored programs

### Anonymous blocks and loops

A block runs once and is not stored. It can use variables, conditions and loops, and if it fails everything it did is undone:

```sql
DECLARE suma DECIMAL(10,2) = 0;
BEGIN
    FOR i IN 2..5 DO
        INSERT INTO ventas.facturas VALUES (i, 2, i * 10);
    END FOR;
    FOR f IN (SELECT total FROM ventas.facturas WHERE cliente = 2) DO
        SET suma = suma + f.total;
    END FOR;
    SELECT suma;
END;
/
```

| Loop | What it does |
|---|---|
| `FOR i IN 1..10 DO ... END FOR` | Repeats with `i` from 1 to 10, both included |
| `FOR f IN (SELECT ...) DO ... END FOR` | One turn per row. Its columns are `f.column` |
| `WHILE condition DO ... END WHILE` | Repeats while the condition is true |

They also work inside functions, procedures and triggers. If you do not need variables, start the block with `DO BEGIN`. A block cannot create tables, and `BEGIN` on its own opens a transaction.

### Functions and procedures

A function returns a value and cannot modify data. A procedure can. `RAISE` stops the program with an error and undoes its changes.

```sql
CREATE FUNCTION con_iva(importe DECIMAL(10,2)) RETURNS DECIMAL(10,2) AS
BEGIN
    IF importe < 0 THEN RAISE 'Importe negativo: ' || importe;
    END IF;
    RETURN importe * 1.16;
END;
/
CREATE PROCEDURE pedir(nuevo INT, quien INT, importe DECIMAL(10,2)) AS
BEGIN
    IF NOT EXISTS (SELECT id FROM clientes WHERE id = quien) THEN
        RAISE 'No existe el cliente ' || quien;
    END IF;
    INSERT INTO pedidos (id, cliente, total) VALUES (nuevo, quien, con_iva(importe));
END;
/
CALL pedir(12, 2, 100);
SELECT con_iva(50);
```

There are also `IF ... ELSEIF ... ELSE`, [loops](#anonymous-blocks-and-loops), `OUT` parameters, and cursors with `OPEN` and `FETCH`. `CREATE OR REPLACE` replaces an existing program.

### Packages

```sql
CREATE PACKAGE ventas AS
    FUNCTION descuento(x INT) RETURNS INT AS BEGIN RETURN x * 10 / 100; END;
    FUNCTION final(x INT) RETURNS INT AS BEGIN RETURN x - descuento(x); END;
END;
/
SELECT ventas.final(100);
```

### Triggers

```sql
CREATE TABLE bitacora (que TEXT);
CREATE TRIGGER anotar AFTER INSERT ON pedidos
BEGIN
    INSERT INTO bitacora VALUES ('Pedido ' || NEW.id);
END;
/
INSERT INTO pedidos (id, total) VALUES (13, 10);
SELECT que FROM bitacora;
```

They can be `BEFORE` or `AFTER`, on `INSERT`, `UPDATE` or `DELETE`. `NEW` is the new row and `OLD` the previous one.

### Scheduled jobs

```sql
CREATE JOB limpiar SCHEDULE '0 3 * * *' AS DELETE FROM bitacora;
SELECT * FROM SYS_JOBS;
DROP JOB limpiar;
```

The schedule works like cron: minute, hour, day, month and day of the week. Jobs only run while the database is open or the server is running.

## Users and permissions

```sql
CREATE USER ana PASSWORD 'una-clave-larga';
GRANT SELECT, INSERT ON pedidos TO ana;
GRANT CREATE TABLE, CREATE PROCEDURE TO ana;
GRANT EXECUTE ON cobrar TO ana;
REVOKE INSERT ON pedidos FROM ana;
ALTER USER ana PASSWORD 'otra-clave-larga';                            -- an administrator
ALTER USER ana PASSWORD 'otra-clave-larga' REPLACE 'una-clave-larga';  -- ana, for their own account
DROP USER ana;
```

`CREATE USER ... PASSWORD '...' ADMIN` creates an administrator. Other users can only log in through the server, not by opening the file. The creation permissions are `TABLE`, `PROCEDURE`, `TRIGGER` and `JOB`.

A program needs the permissions of its caller and those of its owner. **With `GRANT EXECUTE`, the owner's are enough:** `ana` can call `cobrar` even without access to the tables it uses. It works for functions, procedures and whole packages. Grant it only on programs that check what they receive.

## Encryption

| What | How |
|---|---|
| The database file | AES-256-GCM on every page. Detects tampering |
| The network connection | TLS 1.3 and, inside it, AES-256-GCM with a network key that is never sent |
| A single value | X25519 (elliptic curve) and AES-256-GCM |

AES-256 is considered resistant to quantum computers. Elliptic curves are not: a value encrypted with `ENCRYPT` is protected against them while it stays inside the database, but not once it is taken out.

### Encrypting a value

`GEN_KEY_PAIR()` returns a key pair: `publica` is the public key and `privada` the private one. You encrypt with the public key, and only the private key can decrypt:

```
SELECT GEN_KEY_PAIR();
CREATE TABLE tarjetas (id INT PRIMARY KEY, numero BLOB);
INSERT INTO tarjetas VALUES (1, ENCRYPT('4111 1111', 'PUBLIC_KEY'));
SELECT DECRYPT(numero, 'PRIVATE_KEY') FROM tarjetas;
```

The database does not store the private key. Keep it somewhere else: without it, that data cannot be recovered. You cannot search by the contents of an encrypted column.

## Query log

GeraSQL records who ran each statement, when, how long it took and whether it failed. You read it like a table:

```sql
SELECT momento, usuario, duracion_ms, consulta FROM SYS_LOG ORDER BY momento DESC LIMIT 20;
SELECT usuario, COUNT(*) FROM SYS_LOG WHERE error IS NOT NULL GROUP BY usuario;
SELECT momento, consulta, error FROM SYS_LOG WHERE usuario = 'ANA' AND error IS NOT NULL;
```

- **Only administrators can see it.** Access cannot be granted to other users, and entries cannot be changed or deleted with SQL.
- The columns are `momento` (when), `usuario` (user), `duracion_ms` (milliseconds), `error` and `consulta` (statement). If it went well, `error` is `NULL`.
- Passwords are replaced with `***`, and so are the texts in any statement that uses `ENCRYPT` or `DECRYPT`. **All other values are recorded**, including the ones you insert.
- For a program, the call is recorded, not each statement inside it. Jobs appear as `JOB name`.
- It is encrypted in two files next to the database, `gerasql.db-log1` and `gerasql.db-log2`, of up to 64 MB each. When they fill up, the oldest entries are deleted.
- Statements rejected for lack of permission are recorded too. Logins are not.
- In a database created with an earlier version, it turns on by itself when you open it.
- It adds about 8 microseconds to each statement. You notice it in very short reads inside the same program: in one test they went from 155,000 to 67,000 per second. Changes took the same time.
- **You can turn it off** by starting GeraSQL with the environment variable `GERASQL_REGISTRO=no`: with Docker, `-e GERASQL_REGISTRO=no`; as a Linux service, run `sudo systemctl edit gerasql`, add `[Service]` and below it `Environment=GERASQL_REGISTRO=no`, and restart. Without the log you cannot know who did what.

## Backups

From the console, as an administrator:

```
EXPORT DATABASE TO 'copia.sql';
IMPORT DATABASE FROM 'copia.sql';
```

- The file is created on the computer you connect from, and it **is not encrypted**.
- It includes tables, data, indexes, keys, programs and jobs. It does not include users or permissions.
- When importing, everything becomes owned by the administrator who imports. That is why programs and jobs of non-administrators are written as comments: otherwise they would run with administrator permissions. Review them before removing the dashes.
- Backups made with earlier versions do not have this protection. Review their `CREATE` statements for programs and jobs before importing them.
- The import is all or nothing, and it must fit in memory.

For an encrypted backup, close the database or stop the service and copy the `.db` file. If you use the server, also copy the key folder, to a different place.

## Connecting from another computer

1. Install the server with its IP and port, and open that port in the firewall for your network only.
2. On the server, look up the fingerprint and the network key:

   ```
   sudo journalctl -u gerasql | grep huella
   sudo cat /var/lib/gerasql/llave/llave.red
   ```

3. On the other computer:

   ```
   java -jar gerasql-1.0-SNAPSHOT.jar -h 192.168.0.10 -p 5454
   ```

The first time, you have to confirm that the fingerprint matches and type the network key. Copy that key over a safe channel, such as SSH or a USB drive. Both are saved in `.gerasql-servidores`, in your home folder.

## Copies on other servers

A copy follows another server and only accepts queries. Use it to share out reads and to keep the data on another computer.

1. Set up the second server as usual. Its database must have no tables: its users are replaced by those of the main server.
2. Next to its key, create the file `llave.replica` (on Linux, `/var/lib/gerasql/llave/llave.replica`), readable only by its system user, with the details of an administrator of the main server:

```
PRIMARIO=192.168.0.10:5454
HUELLA=AB:CD:...
CLAVE_DE_RED=...
USUARIO=ADMIN
PASSWORD=...
```

3. Restart it. It copies everything and then receives each change, usually in under a second. If the connection drops, it reconnects and receives only what changed.

- **If the main server is lost,** delete `llave.replica` on the copy and restart it: from then on it accepts changes. You have to do this yourself: there is no automatic failover. What was committed just before the failure may not have arrived.
- Whoever has the `llave.replica` file can read all the data of the main server.
- The query log is not copied, and scheduled jobs only run on the main server.

## Programs made for PostgreSQL

GeraSQL also understands the PostgreSQL protocol, so you can use it with libraries such as `pg` for Node.js. It is off. To turn it on, start the server with the variable `GERASQL_POSTGRES=127.0.0.1:5432`:

```js
const pool = new Pool({ host: '127.0.0.1', port: 5432, user: 'admin', password, ssl: { rejectUnauthorized: false } });
const { rows } = await pool.query('SELECT * FROM clientes WHERE id = $1', [7]);
```

- **It is less secure than the normal port:** it uses TLS and a password, but not the network key. Also, `rejectUnauthorized: false` does not check which server you are talking to. Use it on the same computer or on a trusted network.
- The values of `$1` travel separately from the SQL, so there is no injection.
- After an error, a transaction only accepts `ROLLBACK`, as in PostgreSQL.
- Names in double quotes are not case sensitive, and cannot contain spaces or be reserved words.
- There is no `SAVEPOINT`, `COPY`, lists (`ANY($1)`) or query cancellation. `information_schema` only has `tables` and `columns`, and the `pg_` tables are empty. An ORM may need some of this: try it first.
- It is tested with `pg`. Other programs may work, but have not been tested.

## Using it from Java

With the jar on the classpath. A database in a file:

```java
try (Executor base = new Executor(Path.of("tienda.db"))) {

    char[] clave = System.getenv("CLAVE_BASE").toCharArray();

    if (base.sinUsuarios()) {
        base.crearAdministrador("admin", clave);
    } else if (!base.iniciarSesion("admin", clave)) {
        throw new IllegalStateException("Contraseña incorrecta");
    }

    System.out.println(base.execute("SELECT 1"));
}
```

Or connected to a server, where `huella` is its fingerprint and `claveDeRed` its network key:

```java
try (Cliente cliente = new Cliente(new InetSocketAddress("192.168.0.10", 5454), huella, claveDeRed)) {
    if (cliente.iniciarSesion("ana", clave)) {
        cliente.execute("SELECT * FROM pedidos", System.out::print);
    }
}
```

The result is text, and there are no parameters yet. **Do not paste data typed by a user into the SQL:** it would allow SQL injection.

## Using it from other languages

Each language has its own connector, in a separate repository with its instructions and examples in English and Spanish.

| Language | Repository |
|---|---|
| Node.js and TypeScript | [`gerasql-node`](https://github.com/OmarAguilar22/gerasql-node) |
| Python | [`gerasql-python`](https://github.com/OmarAguilar22/gerasql-python) |
| Java | [`gerasql-java`](https://github.com/OmarAguilar22/gerasql-java) |
| PHP | [`gerasql-php`](https://github.com/OmarAguilar22/gerasql-php) |
| Go | [`gerasql-go`](https://github.com/OmarAguilar22/gerasql-go) |
| Rust | [`gerasql-rust`](https://github.com/OmarAguilar22/gerasql-rust) |
| Ruby | [`gerasql-ruby`](https://github.com/OmarAguilar22/gerasql-ruby) |
| C | [`gerasql-c`](https://github.com/OmarAguilar22/gerasql-c) |
| C++ | [`gerasql-cpp`](https://github.com/OmarAguilar22/gerasql-cpp) |

### How they work

A connector is a library you add to your application. It does not open the database file: it talks over the network to the server, the only one that opens it.

```
Your application ──> connector ──> encrypted network ──> GeraSQL server ──> gerasql.db
```

1. It **connects** with TLS 1.3 and checks the server's **fingerprint**. If it doesn't match, it sends nothing.
2. It **encrypts** everything it sends a second time with the **network key**.
3. It **logs in** as a database user, who can only do what their permissions allow.
4. It **sends the SQL** and turns the response into values of the language: a list of rows for a `SELECT` and a message for everything else.

The server has to [listen on the network](#connecting-from-another-computer). Every connector asks for the same data:

| Data | Where it comes from |
|---|---|
| IP and port | The ones you gave when starting the server |
| Fingerprint | The server shows it when it starts |
| Network key | It is in the server's `llave.red` file |
| User and password | The database ones. Better one with [limited permissions](#users-and-permissions) than the administrator |

For example, in Python:

```python
import os
import gerasql

with gerasql.conectar(host='192.168.0.10', port=5454,
                      huella=os.environ['HUELLA'], clave_de_red=os.environ['CLAVE_DE_RED'],
                      usuario='ana', password=os.environ['CLAVE']) as db:
    filas = db.query('SELECT * FROM pedidos WHERE cliente = ?', nombre)
```

- **Values go separately, with `?`.** The connector escapes them and prevents SQL injection. In Node.js they are written inside the query: ``db.query`... WHERE cliente = ${nombre}` ``.
- **Types are kept** in almost all of them: an `INT` arrives as a number and `NULL` as the language's null. `DECIMAL` and dates arrive as text, so no digits are lost. In C and C++ everything arrives as text, except `NULL` and the bytes of a `BLOB`.
- **Reuse the connection:** opening one costs far more than a query, because it checks the password. Open one connection at startup and share it. A transaction (`BEGIN`) belongs to the whole connection: do not use it on a shared one. If it drops, open it again.
- **Each connection handles one query at a time.**
- **The Java one includes a JDBC driver and a Hibernate dialect**, with the Criteria API. There is no ODBC driver.

### Writing another connector

The protocol is in [How it works inside](docs/how-it-works.md#the-protocol). `ConectorCheck` starts a server and runs a connector's tests against it:

```
java -cp "target/classes;target/test-classes" com.gerasql.ConectorCheck node ../gerasql-node/prueba.mjs
```

## Limits

- The server accepts 50 sessions over the network and another 50 from the same computer. Also, each IP can open 50 connections without logging in, and recovers one per second. Logging in does not use them up. There is room for 200 without a session in total: if more arrive, the oldest are closed. This slows down an attack, but does not replace a firewall. To change the 50 sessions, start the server with the variable `GERASQL_CONEXIONES=200`.
- What a statement that changes data returns cannot exceed 64 million characters. A normal `SELECT` does not have this limit.
- A power cut can lose the last entries of the query log, but not your data.
- Transactions share the work statement by statement: while one statement changes rows, those of other connections wait for it to finish. Saving to disk does not count. Neither does finding the rows of an `UPDATE` or `DELETE` that scans the table, unless its `WHERE` has a subquery or one of your functions.
- A transaction can be larger than memory: what does not fit goes to an encrypted temporary file, `gerasql.db-tmp`. The rows changed by a single `UPDATE` or `DELETE` must fit, and so must the table when you add a column with `DEFAULT`, remove one or change its type.
- If the program was not closed properly, opening reads the whole file to verify it. If it was, each page is verified when it is read.
- `LIKE 'abc%'` uses the index of the column, like MariaDB. If the pattern starts with `%` or `_`, or comes from a column or variable, it scans the whole table.
- An index on JSON covers a single field, and cannot be combined with other columns.
- A column can be called `case` or `distinct`. If a minus sign, a parenthesis or another name follows, write its table in front: `tabla.distinct - 1`.

## Development

| Folder | Contents |
|---|---|
| `lexer`, `parser` | Turn SQL into statements |
| `interprete` | Plans and runs queries and programs |
| `catalog` | Tables, indexes, users and permissions |
| `storage` | Pages, encryption, WAL and B+ tree |
| `servidor` | Installers and icons |
| `docs` | [How it works inside](docs/how-it-works.md) |

The tests are programs with a `main` method in `src/test`. Each one prints `OK` if everything is fine:

```
mvn test-compile
java -cp "target/classes;target/test-classes" com.gerasql.SqlCheck
```

On Linux, the separator is `:` instead of `;`.

Work goes from `feature/trabajo` to `develop`, then to `release/qa` for testing, and reaches `master` once it is stable.

Do not commit `.db` or `.db-log` files, `.sql` backups or the key folder.

## License

[MIT](LICENSE): anyone can use, modify and distribute it.
