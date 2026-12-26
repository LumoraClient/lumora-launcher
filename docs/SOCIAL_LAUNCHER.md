# Lumora Social im Launcher: Konto, Limits, Stummschaltung

Ergänzt [SOCIAL.md](SOCIAL.md). Die Adressen und Codes der REST-API stehen in SOCIAL_API.md.

## Mein Social-Konto

Seite „Freunde“, Klick auf den eigenen Namen unten links (oder Einstellungen daneben). Der Abschnitt ersetzt den Chat, solange er offen
ist. Erst beim Öffnen fragt der Launcher den Server.

- **Übersicht:** Name, Rang, dabei seit, geltende Verwarnungen und Strafen mit Grund und Ende.
- **Export:** erst der Speichern-Dialog, dann die Anfrage (der Server erlaubt fünf je Stunde). Eine vorhandene Datei wird nur durch
  eine vollständige ersetzt.
- **Löschung:** bestätigt durch den eigenen Spielernamen, den Rust noch einmal prüft. Bis zum Termin steht oben auf der Seite ein
  Hinweis mit „Konto behalten“.

Bei einem gesperrten Konto gibt es keine Verbindung zum Chat. Übersicht, Export und Löschung gehen trotzdem.

## Technik

| Teil | Ort |
|---|---|
| Anfragen an `/api/v1/me` | `crates/lumora-builds/src/own.rs` (`ReleaseApi::own`) |
| Anmeldung, einmal neu nach 401 | `src/builds.rs` (`own_account`), dieselbe Sitzung wie für Builds |
| Befehle für die Oberfläche | `src/social/account.rs` |
| Oberfläche | `components/social/SocialAccount.svelte`, `SocialDialog.svelte`, `pages/SocialPage.svelte` |

- Das Token bleibt im Speicher. Es gehört zu genau einem Konto: Nach einem Kontowechsel geht keine Anfrage mit der alten Sitzung hinaus.
- Fehlertexte nennen nie den Inhalt einer unlesbaren Antwort. Weiterleitungen folgt der Client nur auf demselben Server.
- Grenzen: Export 64 MB und 10 Minuten, alles andere 1 MB und 45 Sekunden.

## Protokoll

- `hello.caps` ist `["account"]`.
- `welcome.limits`: `message`, `groupName` und `groupDescription` ersetzen die festen Werte (500, 32, 300). Fehlt ein Wert oder ist er
  unsinnig (0, mehr als 4000, 64 oder 2000), gilt der alte.
- `account`: beantragte Löschung und `mutedUntil`. Während einer Stummschaltung steht im Chat statt des Eingabefelds, bis wann sie
  gilt. Sie endet zur angegebenen Zeit von selbst, der Entwurf bleibt erhalten.
- `retryAfter` in Fehlern erscheint als Wartezeit hinter dem Text.

Server ohne diese Felder funktionieren wie bisher.
