<p align="center"><b>English</b> · <a href="como-funciona.md">Español</a></p>

# How GeraSQL works inside

This guide explains what happens from the moment you type a query until the data is on disk. You do not need to know how a database is built: some SQL and some programming are enough.

Each part ends with the source file where it lives, so you can read it. Paths start at `src/main/java/com/gerasql`. The code, its comments and the console are in Spanish.

## Contents

1. [The whole journey](#1-the-whole-journey)
2. [From text to statement](#2-from-text-to-statement)
3. [Choosing how to search](#3-choosing-how-to-search)
4. [How rows are stored](#4-how-rows-are-stored)
5. [Indexes: the B+ tree](#5-indexes-the-b-tree)
6. [Transactions and power cuts](#6-transactions-and-power-cuts)
7. [Reading and writing at the same time](#7-reading-and-writing-at-the-same-time)
8. [Encryption](#8-encryption)
9. [The server](#9-the-server)
10. [Programs](#10-programs)
11. [Practice](#11-practice)
12. [In what order to read the code](#12-in-what-order-to-read-the-code)
13. [Glossary](#13-glossary)

## 1. The whole journey

```mermaid
flowchart TD
    A["SQL text"] --> B["Lexer: splits it into words"]
    B --> C["Parser: builds the statement"]
    C --> D["Executor: permissions and transactions"]
    D --> E["Planificador: chooses how to search"]
    E --> F["Interprete: computes the result"]
    F --> G["StorageEngine: rows and indexes"]
    G --> H["Pager: pages and cache"]
    H --> I["Cifrado: encryption"]
    I --> J[("Disk")]
```

Each piece only talks to the next one. The interpreter does not know that encryption exists, and encryption does not know what a table is. That way, one part can change without touching the others.

## 2. From text to statement

To the program, `SELECT nombre FROM clientes WHERE id = 1` is just a row of letters. Understanding it takes two steps.

**The lexer** cuts it into typed pieces called *tokens*:

```
SELECT   IDENTIFIER(nombre)   FROM   IDENTIFIER(clientes)
WHERE    IDENTIFIER(id)       EQUALS NUMBER(1)
```

**The parser** checks that the order makes sense and builds a tree. The condition in `WHERE id = 1 AND total > 5 + 2` becomes:

```mermaid
flowchart TD
    Y["AND"] --> I["="]
    Y --> M[">"]
    I --> I1["id"]
    I --> I2["1"]
    M --> M1["total"]
    M --> S["+"]
    S --> S1["5"]
    S --> S2["2"]
```

It is computed from the bottom up: first the addition, then the comparisons and finally the `AND`. The shape of the tree already says what goes first, so no parentheses are needed.

The parser has one function per priority level: `OR` calls `AND`, which calls comparisons, which call additions, and so on down to the values. This technique is called *recursive descent*.

**Code:** `lexer/app/Lexer.java`, `parser/app/Parser.java` and `parser/dto/Expression.java`.

## 3. Choosing how to search

The same query can be solved in several ways. To find one customer among 100,000 you can:

- read the whole table, or
- go to an index and read a few pages.

The **planner** estimates a cost for each way and picks the lowest:

| Way | When it pays off |
|---|---|
| Read the whole table | It is small, or almost every row is needed |
| Use an index | You search by equality or range and few rows match |
| In-memory hash table | You join another table by equality and must search many times |

With several tables it also decides the order: it starts with the one that leaves the fewest rows, to repeat less work. With `LEFT`, `RIGHT` and `FULL JOIN` it keeps the written order, because changing it would give a different result.

It does not know the exact contents of the tables. It assumes that an equality keeps one row in 10 and a range one in 3. Sometimes it is wrong: that only takes longer, the result is the same.

`EXPLAIN` shows what it chose. You will use it in [the practice section](#11-practice).

**Code:** `interprete/Planificador.java` chooses and `interprete/Interprete.java` runs.

## 4. How rows are stored

Reading one byte from disk costs almost the same as reading a few thousand. That is why the file is divided into **4096-byte pages**, and a whole page is always read or written.

Inside a page, rows grow from the end and their slots from the beginning:

```
+-----------+--------+--------+---------------+-------+-------+
|  header   | slot 0 | slot 1 |  free space   | row 1 | row 0 |
+-----------+--------+--------+---------------+-------+-------+
              |        +------------------------^       ^
              +-----------------------------------------+
```

A row is found with two numbers: page and slot. If the row moves inside its page, its slot stays the same and the indexes do not notice.

- **A table** is a list of pages: each one stores the number of the next.
- **When a row is deleted**, its space is used again.
- **If a value does not fit**, it goes to other pages and the row keeps where it starts.
- **The catalog**, on page 0, remembers which tables, columns, indexes and permissions exist.
- **The `DEFAULT`** of a column is stored in the catalog as SQL text, and computed on every `INSERT` that does not name it.
- **A sequence** is a row in the `SYS_SECUENCIAS` table with the next number. If it does not advance one by one, `SYS_INCREMENTOS` says by how much. `SERIAL` is an `INT` whose `DEFAULT` asks for that number.

The **cache** keeps recently used pages in memory. When it is full, it drops the one that has gone unused the longest.

**Code:** `interprete/Secuencias.java`, `storage/Page.java`, `storage/RowSerializer.java`, `storage/StorageEngine.java` and `catalog/Catalog.java`.

## 5. Indexes: the B+ tree

An index works like the one in a book: it is sorted and tells you which page each thing is on. GeraSQL uses a **B+ tree**, like MariaDB or PostgreSQL:

```mermaid
flowchart TD
    R["Root: 40 | 80"] --> A["Leaf: 5, 12, 31"]
    R --> B["Leaf: 40, 55, 72"]
    R --> C["Leaf: 80, 91, 99"]
```

To find 55, look at the root: it is between 40 and 80, so go down the middle. Two reads and it is found.

Each node takes one page and holds hundreds of short keys. That makes the tree very shallow: with a hundred keys per node, three levels reach a million rows.

- **Inserting** into a full node splits it in two and tells the node above.
- **Ranges** such as `total > 100` are fast, because keys are in order.
- **`UNIQUE` and `PRIMARY KEY`** are indexes that check whether the key is already there before inserting.

An index speeds up searches, but it has to be updated on every change. Create only the ones you use.

**Code:** `storage/ArbolB.java`. `storage/Tipos.java` turns each value into bytes that sort the same way it does.

## 6. Transactions and power cuts

Moving money between two accounts takes two changes. If the power goes out between them, the money vanishes. A **transaction** guarantees that both are saved, or neither.

To do that, the main file is not touched right away. Changes are first written to another file, the **WAL** (`gerasql.db-wal`):

```mermaid
sequenceDiagram
    participant P as Program
    participant M as Memory
    participant W as WAL
    participant D as .db file
    P->>M: UPDATE
    P->>W: COMMIT: appends the changed pages
    W-->>P: Safe on disk
    Note over W,D: Later
    W->>D: Copies the pages to the file
```

What happens if the power goes out?

| Moment | When you open it again |
|---|---|
| Before `COMMIT` | The change does not exist |
| While writing the WAL | It is incomplete: a checksum detects it and it is discarded |
| After the WAL is saved | The WAL is read and the change is recovered |
| While copying to the file | The WAL is still whole: it is copied again |

Making sure that something is really on disk is slow. If several clients finish at once, there is a single wait for all of them. That is called *group commit*. Their pages are also encrypted and written together, only once even if several clients changed the same one.

When the WAL grows beyond 16 MB, its pages are moved to the file and it starts again empty.

### Read before writing

`INSERT INTO t SELECT * FROM t` reads the same table it writes to. If it inserted while reading, it would find its own new rows and never finish. That is why `INSERT` and `UPDATE` compute every row first and only then write the first one. This mistake is famous and is called the *Halloween problem*.

**Code:** `storage/Wal.java`, `storage/Pager.java`, and the `insertar` and `actualizar` methods in `interprete/Interprete.java`.

## 7. Reading and writing at the same time

If someone adds up all the accounts while someone else moves money between them, the total could be wrong. The easy answer is to make one of them wait. GeraSQL does something else: it keeps **several versions** of each page.

```
Page 7:     version 40        version 41        version 42
                |                                   |
     Ana started reading here               the newest one
```

Ana always sees the version that existed when she started, even if others save changes. That is why reading never waits for writing. This technique is called **MVCC**. PostgreSQL and MariaDB use it too, although they keep versions of each row and GeraSQL of each page.

To write, each transaction works on **its own copy** of the pages it changes, and nobody else sees it until `COMMIT`. It also locks the rows it touches:

1. Ana changes row 1 and Luis changes row 2. The rows are different, so nobody waits, even if they are on the same page.
2. Ana commits. Luis's copy is now out of date, so GeraSQL discards it and applies Luis's changes again on the new page.
3. If Luis wants row 1 before Ana commits, he waits.
4. If Ana waits for Luis and Luis waits for Ana, neither would ever finish. This is a **deadlock**. GeraSQL notices because the waits form a circle, and rolls one of them back.

Statements change rows one by one, but an open transaction does not get in the way between one statement and the next. An `UPDATE` that scans the table first finds its rows in a snapshot, without making anyone wait. When its turn to write comes, it only looks again at the pages that changed since the snapshot. A large database runs several at once, and that is now the main limit.

**Code:** `Pager.Instantanea` and `Pager.Escritura` in `storage/Pager.java`, `storage/Transaccion.java` and `Executor.java`.

## 8. Encryption

Each page is encrypted with **AES-256-GCM** before it goes to disk. Anyone who copies the file only sees meaningless bytes, and if they change one, it is noticed when reading.

The key that encrypts the data is not your password:

```mermaid
flowchart LR
    P["Password"] -->|"600,000 rounds"| K["Slot key"]
    K -->|"opens"| M["Random master key"]
    M -->|"encrypts"| D["Pages"]
```

- Each administrator has a **key slot** with the master key encrypted with their password. So several can open the same database without sharing a password.
- The 600,000 rounds make checking a password slow. You do not notice it, but someone trying millions of them will take a very long time.

One attack remains: replacing a page with an old version of itself, which is also properly encrypted. Against that there is a **Merkle tree**, which sums up every page in a single value:

```mermaid
flowchart TD
    S["Seal"] --> A["Digest 1-2"]
    S --> B["Digest 3-4"]
    A --> P1["Page 1"]
    A --> P2["Page 2"]
    B --> P3["Page 3"]
    B --> P4["Page 4"]
```

If any page changes, the seal changes. And when one is modified, only its path upwards is recomputed, not the whole file.

Reading the whole database on every start would be slow. So, when it closes properly, the summary of each page is saved in `gerasql.db-huellas`. On opening, it is enough to check that those summaries give the seal, and each page is compared with its own when it is read. If the file is missing, does not match or the program was not closed properly, everything is verified as before. That is why it is safe to delete.

The query log is encrypted in separate files, with its own key stored inside the database. It does not use the WAL, so recording a read never waits for the disk.

**Code:** `storage/Registro.java`, `storage/Cifrado.java`, `storage/Credencial.java` and `storage/Merkle.java`. The `ENCRYPT` function is in `interprete/CurvaEliptica.java`.

## 9. The server

A single program opens the file and the others connect to it. From the same computer they use a local *socket*; from another one, the network:

```mermaid
flowchart LR
    C1["Local client"] -->|"socket"| S["Server"]
    C2["Another computer"] -->|"TLS 1.3 + network key"| S
    S --> D[("gerasql.db")]
```

- **The fingerprint** identifies the server, as in SSH. If it changes, the client does not connect.
- **The network key** is a secret you copy once to each computer. Without it, nobody even gets to try passwords.
- **Limits:** it accepts 50 sessions over the network and another 50 from the same computer (configurable with `GERASQL_CONEXIONES`), and each IP can open 50 connections without logging in.
- **Replicas:** a copy connects like just another client, compares the fingerprints of its pages and receives only the ones that changed; after that it only accepts reads.
- **PostgreSQL protocol:** on another optional port (`GERASQL_POSTGRES`), the server speaks protocol 3.0 for libraries that already use it.
- Large results are sent in parts, so they do not fill the memory.

**Code:** `Servidor.java`, `Cliente.java`, `Canal.java`, `Tls.java`, `ClaveDeRed.java`, `Replica.java` and `Postgres.java`.

### The protocol

What a connector needs. Integers are 4 bytes, big-endian, and a **message** is its length in bytes plus the text in UTF-8.

1. **TLS 1.3.** The fingerprint is the SHA-256 of the certificate, in hexadecimal. It is checked before sending anything.
2. **Network key.** Each side sends 32 random bytes. The key for each direction is `HMAC-SHA256(key, direction + client random + server random)`, where `direction` is `cliente` (what the client sends) or `servidor`. From then on everything travels in chunks of up to 16384 bytes: length of the encrypted chunk, then AES-256-GCM with its 16-byte tag at the end. The nonce is 4 zero bytes and the chunk number, in 8 bytes, starting at 0 in each direction.
3. **Login.** Three messages: `GeraSQL/1 json`, user and password. If the response is an error with no text, the user or the password is wrong.
4. **Statements.** One message for each, then wait for its response.

A **response** is zero or more parts (byte `0` and a message) and an ending: byte `1` if it succeeded or `2` if it failed, one byte telling whether a transaction is open, and a message with the error. The parts are joined and read line by line, each one in JSON:

- A `SELECT`, a `SHOW` or a change with `RETURNING` starts with the columns, `[["id","INT"],["nombre","TEXT"]]`, followed by one list per row, `[1,"Ana"]`. `INT`, `BIGINT`, `FLOAT`, `BOOL`, `JSON` and `NULL` arrive as such. Everything else is text, including `DECIMAL`, so no digits are lost.
- Everything else is strings with the server's message, `"Registros actualizados: 3"`.

## 10. Programs

Functions, procedures, triggers and blocks go through the same parser. The interpreter walks their statements one by one and keeps variables in a *scope*, which is a table of names and values.

- **The text is stored**, in the `SYS_OBJETOS` table. It is parsed again when the database opens.
- **An anonymous block** is not stored: it is parsed, run and forgotten.
- **If it fails halfway**, everything it did is undone.
- **The permissions** of a stored program are the ones that its caller and its owner have in common. With `GRANT EXECUTE`, the owner's are enough for that caller.

**Code:** `interprete/Rutinas.java`, `interprete/Ambito.java` and `interprete/Interprete.java`.

## 11. Practice

Open the console with a new database and try this. Each block ends with `/` on its own line.

**1. Fill a table with a loop:**

```sql
CREATE SCHEMA practica;
CREATE TABLE practica.ventas (id INT PRIMARY KEY, cliente INT, total DECIMAL(10,2));
DO BEGIN
    FOR i IN 1..5000 DO
        INSERT INTO practica.ventas VALUES (i, i / 50, i * 1.5);
    END FOR;
END;
/
SELECT COUNT(*), SUM(total) FROM practica.ventas;
```

**2. See how the plan changes when you create an index:**

```sql
EXPLAIN SELECT * FROM practica.ventas WHERE cliente = 20;
CREATE INDEX por_cliente ON practica.ventas (cliente);
EXPLAIN SELECT * FROM practica.ventas WHERE cliente = 20;
```

Before, it says `toda la tabla` (the whole table), and afterwards `índice por_cliente`. What will it say if you search for `cliente + 0 = 20`? Try it: the index stores `cliente`, not the result of a calculation, so it is no longer useful.

**3. Undo a mistake:**

```sql
BEGIN;
DELETE FROM practica.ventas;
SELECT COUNT(*) FROM practica.ventas;
ROLLBACK;
SELECT COUNT(*) FROM practica.ventas;
```

**4. Make a block fail halfway:**

```
DO BEGIN
    DELETE FROM practica.ventas WHERE id <= 100;
    RAISE 'something went wrong';
END;
/
```

Count the rows again: none are missing.

**5. Check the encryption.** Close the console and search `gerasql.db` for some text you stored. It will not be there.

**6. Simulate a power cut.** Insert some rows, kill the program from the task manager and open it again. The committed rows are still there.

## 12. In what order to read the code

1. `lexer/app/Lexer.java`: short and with no dependencies.
2. `parser/app/Parser.java`: start at `parseSelect` and follow the calls.
3. `storage/Page.java`: how 4096 bytes are organised.
4. `storage/StorageEngine.java`: inserting, finding and deleting rows.
5. `storage/ArbolB.java`: the most interesting algorithm.
6. `interprete/Planificador.java` and `interprete/Interprete.java`.
7. `storage/Wal.java` and `storage/Pager.java`: the hardest part. Leave it for last.
8. `Replica.java` and `Postgres.java`: how a copy is synchronised and how PostgreSQL clients are served.

The tests in `src/test` also teach: they show what must happen in each case, and what must fail.

**Ideas for your first change**, from easier to harder: a `REPLACE` function, a `ROUND` function, `EXCEPT` and `ALTER TABLE ... RENAME TO`.

## 13. Glossary

| Word | Meaning |
|---|---|
| Page | A 4096-byte piece. The least that is read or written |
| Token | Each piece of a statement: a word, a number, a symbol |
| B+ tree | A sorted, very shallow tree used by indexes |
| Plan | The way chosen to solve a query |
| Transaction | A group of changes that are all saved, or none |
| WAL | The file where changes are written before being applied |
| MVCC | Keeping several versions so that reading does not wait for writing |
| Catalog | Where the database remembers its tables and permissions |
| Schema | A named group of tables: `ventas.clientes` |
| Replica | A read-only copy that follows another server |
| Anonymous block | A program that runs once and is not stored |
