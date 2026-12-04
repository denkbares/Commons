# Regel-Engine für RDF4J (`inference/rules`)

Eigene Vorwärtsinferenz für RDF4J-Stores, damit Rulesets wie OWL-Horst ohne GraphDB laufen. Genutzt von den Configs
`OWL_HORST_RDF4J_OPTIMIZED` und `OWL_HORST_RDF4J_OPTIMIZED_WITH_PROPERTY_CHAINS` (MemoryStore mit den Optimizern der
`*_RDF4J_OPTIMIZED`-Profile).

## Bausteine

| Klasse | Aufgabe |
|---|---|
| `PieRuleSet` | liest Regeldateien im `.pie`-Format von GraphDB: Prefixe, Axiome, Regeln mit Prämissen, `[Constraint a != b]`, `[Context <iri>]` (Hilfs-Statements), `[Cut]` wird ignoriert |
| `RuleEngine` | hält alle Statements (explizit, inferiert, Hilfskontexte) in eigenen Int-Indizes (je Kontext Prädikat→Subjekt→Objekte und Prädikat→Objekt→Subjekte) und berechnet die Hülle |
| `RuleSetInferencer` | Sail-Schicht über dem Store, eine Engine je Repository, Schreibtransaktionen nacheinander; `shutDown` gibt die Engine frei |
| `RuleSetInferencerConnection` | sammelt die Änderungen einer Transaktion und schreibt die inferierten Statements in den Store |
| `RuleSetVerifier` | für Tests: vergleicht jede Aktualisierung mit der vollen Neuberechnung (siehe unten) |
| `RuleSetInferencerConfig` / `…Factory` | Sail-Konfiguration (`des:RuleSetInferencer`, Regeldatei als Klassenpfad-Ressource) |

Regeldateien: `src/main/resources/com/denkbares/semanticcore/inference/rules/`, aus GraphDBs
`builtin_Rules-horst-optimized-with-property-chains.pie` übernommen (mit und ohne die Chain-Regeln), dazu Regel `rdf1`
(jedes Prädikat ist `rdf:Property`), die GraphDB intern anwendet.

**Nicht nachgebildet: `owl:sameAs`.** GraphDB wendet `sameAs` intern an (`disable-sameAs=false`): symmetrisch,
transitiv, reflexiv für die beteiligten Knoten, und jede Aussage gilt auch für die gleichgesetzten Knoten (Subjekt,
Prädikat, Objekt; nicht für Literale). Die Regeldateien leiten `sameAs` nur über `owl:FunctionalProperty` und
`owl:InverseFunctionalProperty` ab und wenden es nicht an. Bisher hat kein Wiki `sameAs`; Einzelheiten und Kosten in
`KnowWE-SSP/KnowWE-Plugin-CBX/documentation/ruleset-vergleich.md`.

## Ablauf

- **Laden** (`load`): alle expliziten Statements und die Axiome, dann semi-naiv: Jedes neue Statement wird gegen jede
  passende Prämisse jeder Regel gelegt, die übrigen Prämissen werden mit allen bekannten Statements verbunden (die
  Prämisse mit den wenigsten Kandidaten zuerst). Inferierte Statements mit Literal als Subjekt werden wie bei GraphDB
  nicht abgeleitet.
- **Hinzufügen** (`update`): nur die neuen Statements laufen durch die Regeln.
- **Entfernen** (`update`): Delete and Rederive (DRed).
  1. *Überlöschen:* Ausgehend von den entfernten expliziten Statements wird alles markiert, was mit ihrer Hilfe
     ableitbar war, auch über andere markierte Statements, berechnet auf dem Stand vor dem Entfernen. Explizite
     Statements und Axiome werden nie markiert. Regelinstanzen, deren Folgerung eine ihrer eigenen Prämissen ist,
     werden nicht verfolgt: Sie stützen ein Statement nie allein, weil der letzte Schritt einer kürzesten Herleitung
     das Statement nicht selbst benutzt. Beispiel: `proton_TransitiveOver` mit dem Axiom
     `rdf:type psys:transitiveOver rdfs:subClassOf` leitet `y rdf:type c` aus `y rdf:type c` und `c rdfs:subClassOf c`
     ab. Ein entferntes `c rdfs:subClassOf d` markiert `c rdf:type rdfs:Class` (Domain von `rdfs:subClassOf`), dann
     `c rdfs:subClassOf c` (`rdfs8_10`); über diese Instanzen würden danach alle `y rdf:type c` und alles, was daran
     hängt, markiert. Ebenso bei jeder transitiven Property `t` über `d t d`, und bei Properties nach jedem entfernten
     Statement mit ihr als Prädikat (`p rdf:type rdf:Property`, `p rdfs:subPropertyOf p`). Am Taurok-Wiki markierten 7
     entfernte Statements ohne diese Regel 21 456 statt 64.
  2. Die markierten Statements kommen aus den Indizes.
  3. *Neu ableiten:* Für jedes markierte Statement wird geprüft, ob eine Regel es aus den verbliebenen Statements in
     einem Schritt ableitet (Konsequenz mit dem Statement unifizieren, Prämissen suchen). Die so gefundenen werden
     wieder eingefügt, von ihnen aus läuft die normale Vorwärtsinferenz.
  4. Gemeldet werden nur die Unterschiede: zu entfernende inferierte Statements (markiert und nicht wieder abgeleitet)
     und neue, darunter entfernte explizite Statements, die weiter gelten (wieder abgeleitet oder Axiom).

  Würde Schritt 1 mehr als die Hälfte aller Statements markieren (mindestens 1000, im Konstruktor einstellbar),
  rechnet die Engine stattdessen alles neu. Lange Listen in den Indizes
  (mehr als 32 Werte) führen eine Positionstabelle, Entfernen ist damit linear in der Zahl der markierten Statements
  (200 000 Instanzen einer Klasse: Oberklasse entfernen 0,47 s, alles neu laden 1,2 s). Im Index nach Objekt braucht
  die Tabelle nur Schritt 2; sie entsteht dort beim Entfernen und wird danach verworfen.
- **Werte:** Die Engine führt jeden Wert in kanonischer Form (`RuleEngine.canonical`). RDF4Js `MemIRI` ist unter den
  Werten seiner Factory nur sich selbst gleich; vor dem Fix in `OptimizedMemValueFactory` (denkbares-Commons 73dd63f)
  konnte eine Factory bei parallelem Anlegen zwei Instanzen derselben IRI haben. Das Wörterbuch vergisst Werte nicht
  einzeln; hält es mehr als drei Werte je Statement plus 10 000 (im Konstruktor einstellbar), baut sich die Engine aus
  ihren expliziten Statements neu auf. Am Store ändert das nichts.

## Speicher

Die Engine hält alle Statements des Stores ein zweites Mal, ihre Indizes sind deshalb knapp gehalten:

- Je Kontext und Prädikat ein `Index` Subjekt→Objekte und einer Objekt→Subjekte: offene Adressierung über `int`
  (`IntIntMap`). Der einzige Wert, den die meisten Schlüssel haben, steht direkt in der Tabelle; erst ab zwei Werten
  gibt es eine `IntList`.
- Die expliziten Statements stehen in einem eigenen Index nach Prädikat und Subjekt (`TripleSet`), nicht als Objekte.
- Das Wörterbuch (`Dictionary`) hält die Werte in einem Feld nach Id und die Ids in einer Tabelle mit offener
  Adressierung, ohne Eintragsobjekt und `Integer` je Wert: ≈ 12 statt ≈ 60 Byte je Wert.
- Warteschlange und Ergebnis von `load` sind `int`-Felder (`IntQueue`, `Triples`); die Statements des Ergebnisses
  entstehen erst beim Lesen (`StatementList`). Das Wörterbuch wird bei `clear` ersetzt, nicht geleert, damit solche
  Listen gültig bleiben.
- Beim Abgleich (`match`) werden die Tabellen ohne Kopie durchlaufen. Das ist sicher, weil dabei nur hinzugefügt wird:
  Hinzufügen verschiebt keine Einträge, und eine wachsende Tabelle wird durch eine neue ersetzt.

Synthetische Ontologie mit 200 000 Instanzen, OWL-Horst (1,4 Mio. explizite, 11,8 Mio. Statements insgesamt),
gemessen am 04.12.2026:

| | vorher (Hash-Maps, `Fact`-Objekte) | jetzt |
|---|---|---|
| Engine nach `load` | 1 087 MB (97 B/Statement) | 454 MB (40 B/Statement) |
| nach einem Update (2 000 entfernt, 2 000 neu) | 1 741 MB (Positionstabellen bleiben) | 457 MB |
| grobe Spitze während `load` | +3,3 GB | +1,7 GB |
| `load` / Update | 56 s / 3,4 s | 31 s / 1,0 s |

In KnowWE (6 Ontologien mit je 20 000 importierten Instanzen, Turtle-Edits mit Entfernen und Neuableiten, CI, abwechselnd
gemessen): lebender Heap 2,33 → 1,88 GB, über 10 Full-Recompiles ohne Anstieg; Full-Recompile 12,0 → 10,8 s,
Edit-Compile 235 → 200 ms (Mediane).

Wird ein Core ersetzt (Neu-Compile), gibt `RuleSetInferencer.shutDown` die Engine frei, auch wenn noch jemand das
alte Repository hält.

## Connection und Transaktionen

- RDF4J meldet dieselbe Änderung unter Umständen mehrfach, z. B. ein zweites `remove` desselben Statements, solange
  in der Transaktion nicht gelesen wurde. Die Meldungen werden deshalb nicht gegeneinander aufgerechnet. Hat die
  letzte Meldung eines Tripels es hinzugefügt, ist es explizit; hat sie es entfernt, entscheidet der Store, denn es
  kann in einem anderen Kontext weiter (oder neu) explizit sein.
- Lesen in der Transaktion löst `flushUpdates` aus; die Engine wird dann mehrmals je Transaktion aktualisiert.
- `clear(...)` meldet die entfernten Statements einzeln (die Connection ist Listener) und wird wie jedes Entfernen
  inkrementell verarbeitet.
- Scheitert ein Commit, bleibt die Transaktion, wie RDF4J sie lässt, aktiv: mit den Änderungen, die die Engine
  übernommen hat, und mit der Schreibsperre, bis ein weiterer Commit gelingt oder `rollback()`/`close()` sie beenden.
- **Isolation:** Mit `SNAPSHOT` oder `SERIALIZABLE` ändert eine Transaktion den Stand ihres Beginns, die Engine kennt
  aber den zuletzt committeten. Hat seit dem Beginn eine andere Transaktion Änderungen committet, werden die
  Änderungen einer solchen Transaktion mit `SailConflictException` abgewiesen (wer zuerst committet, gewinnt); der
  Aufrufer muss zurückrollen und es erneut versuchen. Als committet zählt eine Änderung erst, wenn auch die nach dem
  Commit geschriebenen inferierten Statements (siehe unten) im Store sind. Lesende Transaktionen sperren nichts. Der
  Standard `SNAPSHOT_READ` liest den zuletzt committeten Stand und ist nicht betroffen.

## Fallen in RDF4J (4.3.15)

- **Explizit entfernen + inferiert hinzufügen in einer Transaktion:** Der MemoryStore verliert das Statement beim
  Commit ganz, in beiden Reihenfolgen und auch mit `flushUpdates` dazwischen. Davon betroffen ist jedes explizit
  entfernte Statement, das weiter gilt. Die Connection schreibt solche inferierten Statements deshalb nach dem Commit
  in einer zweiten, kurzen Transaktion (`deferred`). Bis dahin fehlen sie, für andere Leser kurz und für die eigene
  Transaktion bis zum Commit. Der umgekehrte Fall (explizit hinzufügen, inferiert entfernen) ist unproblematisch.
- **Connection mit offenem Ergebnis schließen:** RDF4J wirft „Connection closed before all iterations were closed“,
  GraphDB nicht. `TupleQueryResult.close()` (das Ergebnis von `SemanticCore.sparqlSelect`) schloss erst die Connection,
  dann das Ergebnis; mit RDF4J-Rulesets scheiterte das bei jedem nicht zu Ende gelesenen Ergebnis (aufgefallen im
  DataFolder-Bau). Jetzt wird erst das Ergebnis geschlossen (`TupleQueryResultCloseTest`).

## Prüfen und Testen

- `RuleSetVerifier`, Systemproperty `semanticcore.ruleset.verify=true`: Jede Aktualisierung wird gegen eine frisch
  geladene Engine verglichen (inklusive Hilfs-Statements), dazu der Store innerhalb der Transaktion und nach dem Commit
  (nur bei Transaktionen, die etwas geändert haben). Unterschiede werden als `RULESET-VERIFY FAILED` geloggt und
  gezählt (`RuleSetVerifier.getFailures()`). Nur für Tests, verdoppelt die Arbeit je Commit.
- `RuleEngineUpdateTest`: Zufallsvergleich gegen die volle Neuberechnung mit allen Konstrukten der Regeln, Blank Nodes
  und getypten Literalen, je Ruleset 150 Ontologien × 25 Schritte, auch mit erzwungenem Rückfall auf die volle
  Neuberechnung; lange Listen; Verdichtung des Wörterbuchs. Gegenprobe mit absichtlich eingebauten Fehlern (kein
  Neuableiten, Hilfskontexte nicht löschen, Store-Protokoll falsch, Prüfung ohne Variablen-Prädikat, Löschen ohne
  Folgeschritte): alle rot.
- `RuleSetInferencerTest.randomTransactionsInARepository…` (beide Rulesets): 200 Transaktionen mit Entfernen,
  Hinzufügen, wiederholten Änderungen, Lesen zwischendurch, Statements in zwei Kontexten (entfernt aus allen, nur aus
  dem Default-Graph oder nur aus dem Kontext), Rollback und `clear`.
- `RuleSetInferencerTransactionTest`: dasselbe Statement mehrfach in einer Transaktion, Statements in mehreren
  Kontexten und aus einem entfernt, Lesen zwischen Änderungen, explizite Axiome, zwei Connections mit `SNAPSHOT_READ`,
  `SNAPSHOT` und `SERIALIZABLE` (Konflikt), Snapshot-Transaktion, die zwischen Commit und nachgeschriebenen
  Statements beginnt (Konflikt), lesende Snapshot-Transaktion blockiert keinen Schreiber, gescheiterter Commit mit
  anschließendem erneutem Commit bzw. Rollback (ein zweiter Schreiber wartet), Prüfung bei lesenden Connections. Mit der früheren Aufrechnung der Meldungen, mit einem Abgleich, der entfernte Tripel nur für bekannte
  explizite Statements im Store nachschlägt, und mit dem Commit-Zähler vor dem Nachschreiben schlagen er bzw. der
  Zufallstest fehl. Gemeinsame Hilfen: `RuleSetTestSupport`.
- `RuleSetIncrementalEditTest` (KnowWE-SSP, KnowWE-Plugin-CBX): Taurok-Test-Wiki mit diesem Ruleset, Änderungen an
  TSM, Locations-Tabelle, Turtle, Kabeln und Fehlerbildern, Seiten löschen und neu anlegen, mehrere Seiten in einem
  Compile und Zufallsrunden; nach jedem Compile Prüfung wie oben und Vergleich mit GraphDB `OWL_HORST_OPTIMIZED` auf
  denselben expliziten Statements.
