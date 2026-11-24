import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.*;

public class Notifier {
    // Adresse der veröffentlichten Seite; per Umgebungsvariable LIVE_URL überschreibbar
    // Nur HTTPS-Adressen werden akzeptiert
    static final String LIVE = Optional.ofNullable(System.getenv("LIVE_URL")).map(String::strip)
            .filter(x -> x.startsWith("https://"))
            .map(x -> x.endsWith("/") ? x : x + "/")
            .orElse("https://tilsturm2506-pixel.github.io/Stundenplan-Neu/");
    // ntfy-Themen: nur Buchstaben, Ziffern, - und _ (verhindert manipulierte Ziel-URLs)
    static final Pattern TOPIC = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(java.time.Duration.ofSeconds(15)).build();
    // Uhrzeit, zu der die Tagesübersicht auf dem Handy ankommt
    static final LocalTime MORNING = LocalTime.of(6, 30);
    // In stundenplan.json gemerkt: bis zu welchem Tag die Tagesübersicht schon bei ntfy eingeplant ist
    static final Pattern MORNING_STATE = Pattern.compile("\"morning\":\"(\\d{4}-\\d{2}-\\d{2})\"");
    static final ZoneId BERLIN = ZoneId.of("Europe/Berlin");
    static final DateTimeFormatter DM = DateTimeFormatter.ofPattern("dd.MM.");

    static String s(String n) { return "(?<" + n + ">(?:[^\"\\\\]|\\\\.)*)"; }
    static String ns(String n) { return "(?:null|\"" + s(n) + "\")"; }
    static final Pattern P = Pattern.compile(
            "\\{\"date\":\"" + s("date") + "\",\"start\":\"" + s("start") + "\",\"end\":\"" + s("end")
                    + "\",\"type\":\"" + s("type") + "\",\"title\":\"" + s("title") + "\",\"group\":" + ns("group")
                    + ",\"lecturer\":" + ns("lec") + ",\"room\":" + ns("room") + ",\"note\":" + ns("note")
                    + ",\"changed\":(?<ch>true|false)\\}");

    record Row(String date, String start, String type, String title, String group, String room) {
        String key() { return date + "|" + start + "|" + type + "|" + title + "|" + (group == null ? "" : group); }
        String text() { return title + " am " + LocalDate.parse(date).format(DM) + " " + start; }
    }

    static String key(Event e) {
        return e.date() + "|" + e.start() + "|" + e.type() + "|" + e.title() + "|" + (e.group() == null ? "" : e.group());
    }

    public static String fetchPrevious() {
        try {
            HttpResponse<String> r = HTTP.send(
                    HttpRequest.newBuilder(URI.create(LIVE + "stundenplan.json")).timeout(java.time.Duration.ofSeconds(20)).build(),
                    HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            return r.statusCode() == 200 ? r.body() : null;
        } catch (Exception e) { return null; }
    }

    static List<Row> parse(String json) {
        List<Row> out = new ArrayList<>();
        Matcher m = P.matcher(json);
        while (m.find()) out.add(new Row(m.group("date"), m.group("start"), m.group("type"), m.group("title"), m.group("group"), m.group("room")));
        return out;
    }

    /**
     * Verschickt Änderungs-Meldungen und plant die Tagesübersicht ein.
     * Rückgabe: Tag, bis zu dem die Tagesübersicht eingeplant ist (wird in stundenplan.json gespeichert).
     */
    public static String run(String prevJson, List<Event> events) {
        String prevMorning = prevMorning(prevJson);
        String topic = System.getenv("NTFY_TOPIC");
        if (topic == null || topic.isBlank()) { System.out.println("ntfy: kein Thema gesetzt, keine Benachrichtigungen"); return prevMorning; }
        topic = topic.strip();
        if (!TOPIC.matcher(topic).matches()) { warn("ntfy: ungültiges Thema, keine Benachrichtigungen"); return prevMorning; }
        String trigger = System.getenv("EVENT_NAME");
        boolean test = "workflow_dispatch".equals(trigger);
        ZonedDateTime now = ZonedDateTime.now(BERLIN);
        LocalDate today = now.toLocalDate();

        // 1) Änderungen seit dem letzten veröffentlichten Stand (nur bei geplanten Läufen)
        if ("schedule".equals(trigger)) {
            if (prevJson == null) System.out.println("ntfy: vorheriger Stand nicht abrufbar, Änderungsvergleich übersprungen");
            else {
                Map<String, Row> old = new LinkedHashMap<>();
                for (Row r : parse(prevJson)) if (r.date().compareTo(today.toString()) >= 0) old.put(r.key(), r);
                List<String> out = new ArrayList<>();
                for (Event e : events) {
                    if (e.date().isBefore(today)) continue;
                    Row r = old.remove(key(e));
                    String t = e.title() + " am " + e.date().format(DM) + " " + e.start();
                    if (r == null) out.add("Neu: " + t + (e.room() != null ? " (" + e.room() + ")" : ""));
                    else if (!Objects.equals(r.room(), e.room()))
                        out.add("Raum: " + t + ": " + (r.room() == null ? "-" : r.room()) + " -> " + (e.room() == null ? "-" : e.room()));
                }
                for (Row r : old.values()) out.add("Entfällt: " + r.text());
                if (out.isEmpty()) System.out.println("ntfy: keine Änderungen");
                else {
                    if (out.size() > 8) { int n = out.size() - 8; out = new ArrayList<>(out.subList(0, 8)); out.add("… und " + n + " weitere"); }
                    send(topic, "Änderungen im Stundenplan\n" + String.join("\n", out), null);
                }
            }
        }

        // 2) Test über "Run workflow": sofort die heutige Übersicht
        if (test) {
            List<Event> td = on(events, today);
            send(topic, td.isEmpty() ? "Test: Heute keine Termine im Plan." : summary(td), null);
        }

        // 3) Tagesübersicht: GitHub startet geplante Läufe sehr unzuverlässig. Deshalb plant jeder Lauf
        //    die Übersicht für heute (falls noch vor 6:30) und morgen bei ntfy ein; ntfy stellt sie
        //    pünktlich um 6:30 zu. Der gemerkte Stand verhindert doppelte Einplanung.
        LocalDate done = prevMorning == null ? today.minusDays(1) : LocalDate.parse(prevMorning);
        for (LocalDate d : List.of(today, today.plusDays(1))) {
            if (!d.isAfter(done)) continue;
            ZonedDateTime at = d.atTime(MORNING).atZone(BERLIN);
            if (!at.isAfter(now.plusMinutes(1))) continue;   // für heute schon zu spät
            List<Event> de = on(events, d);
            if (!de.isEmpty()) {
                if (!send(topic, summary(de), at)) break;   // fehlgeschlagen: beim nächsten Lauf erneut versuchen
                System.out.println("ntfy: Tagesübersicht für " + d + " auf " + at.toLocalTime() + " Uhr eingeplant");
            }
            done = d;
        }
        return done.toString();
    }

    static String prevMorning(String json) {
        if (json == null) return null;
        Matcher m = MORNING_STATE.matcher(json);
        return m.find() ? m.group(1) : null;
    }

    static List<Event> on(List<Event> events, LocalDate d) {
        return events.stream().filter(x -> x.date().equals(d)).toList();
    }

    static String summary(List<Event> td) {
        StringBuilder sb = new StringBuilder("Heute: " + td.size() + (td.size() == 1 ? " Termin" : " Termine") + " · "
                + td.get(0).start() + "–" + td.get(td.size() - 1).end() + " Uhr");
        for (Event x : td)
            sb.append("\n").append(x.start()).append("–").append(x.end()).append(" ")
                    .append(x.type()).append(" ").append(x.title())
                    .append(x.room() != null ? " (" + x.room() + ")" : "");
        return sb.toString();
    }

    // Erscheint im GitHub-Lauf als gelbe Warnung, damit Fehler nicht unbemerkt bleiben
    static void warn(String msg) { System.out.println("::warning::" + msg); }

    /** Sendet an ntfy; mit {@code at} wird die Nachricht erst zu diesem Zeitpunkt zugestellt. */
    static boolean send(String topic, String body, ZonedDateTime at) {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create("https://ntfy.sh/" + topic)).timeout(java.time.Duration.ofSeconds(20))
                        .header("Title", "Stundenplan").header("Tags", "calendar").header("Click", LIVE);
                if (at != null) b.header("At", String.valueOf(at.toEpochSecond()));
                HttpResponse<String> r = HTTP.send(b.POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build(),
                        HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (r.statusCode() / 100 == 2) { System.out.println("ntfy: gesendet (HTTP " + r.statusCode() + ")"); return true; }
                warn("ntfy: Versuch " + attempt + " abgelehnt, HTTP " + r.statusCode() + " " + r.body().strip());
            } catch (Exception e) {
                warn("ntfy: Versuch " + attempt + " fehlgeschlagen: " + e);
            }
            try { Thread.sleep(3000L * attempt); } catch (InterruptedException ie) { Thread.currentThread().interrupt(); return false; }
        }
        return false;
    }
}
