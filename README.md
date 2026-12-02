# PluginUpdater (Paper + Velocity)

Laedt Plugins von deinen eigenen Links, speichert sie unter dem Listennamen (z. B. `ViaVersion.jar`),
ersetzt alte Versionen und meldet Admins im Chat, wenn ein Neustart noetig ist.

## Bauen (JDK 21)
```
gradle build
```
(Einmalig `gradle wrapper`, danach `gradlew build`.)
Fertige Dateien:
- `paper/build/libs/PluginUpdater-Paper-1.0.0.jar`  -> in den `plugins`-Ordner deiner Paper-Server
- `velocity/build/libs/PluginUpdater-Velocity-1.0.0.jar` -> in den `plugins`-Ordner von Velocity

## Liste anpassen
`plugins/PluginUpdater/config.yml` (Paper) bzw. `plugins/pluginupdater/config.yml` (Velocity):
```yaml
plugins:
  ViaVersion: "ViaVersion.download.de/latest"
  ViaBackwards: "https://example.com/viabackwards/latest"
```
Links muessen direkt auf die JAR zeigen. Ohne `http://` wird `https://` ergaenzt.

## Ablauf
1. Alle X Minuten (Config) wird jeder Link geladen und per SHA-256 mit der installierten Datei verglichen.
2. Plugin noch nicht vorhanden: wird sofort als `Name.jar` installiert (aktiv nach Neustart).
3. Neue Version: wird bereitgelegt und beim Herunterfahren eingespielt (alte Datei weg, `Name.jar` neu).
   Ist die Datei gesperrt (Windows): Paper kopiert sie nach `plugins/update` (Paper spielt sie beim naechsten Start
   ein, Dateiname bleibt dann der alte); Velocity versucht es beim naechsten Start erneut.
4. Chat-Meldung an Admins; Admins, die spaeter joinen, werden an offene Neustarts erinnert.

## Befehle / Rechte
- Paper: `/pluginupdater [check|reload|list]` (Alias `/pupdate`), Rechte `pluginupdater.admin`, `pluginupdater.notify` (Standard: OP)
- Velocity: `/vupdater [check|reload|list]`. Velocity hat keine OPs: Rechte per LuckPerms vergeben
  oder Namen in `notify-players` eintragen.
