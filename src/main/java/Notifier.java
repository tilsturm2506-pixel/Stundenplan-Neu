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
    // Müssen zu den Morgen-Crons in .github/workflows/update.yml passen (Stunde in UTC)
    static final Map<String, Integer> MORNING_CRONS = Map.of("30 4 * * *", 4, "30 5 * * *", 5);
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

    public static void run(String prevJson, List<Event> events) {
        String topic = System.getenv("NTFY_TOPIC");
        if (topic == null || topic.isBlank()) return;
        topic = topic.strip();
        if (!TOPIC.matcher(topic).matches()) { System.err.println("ntfy: ungültiges Thema, keine Benachrichtigung"); return; }
        String trigger = System.getenv("EVENT_NAME");
        boolean test = "workflow_dispatch".equals(trigger);
        if (!"schedule".equals(trigger) && !test) return;
        LocalDate today = LocalDate.now(BERLIN);

        if (prevJson != null && !test) {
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
            if (!out.isEmpty()) {
                if (out.size() > 8) { int n = out.size() - 8; out = new ArrayList<>(out.subList(0, 8)); out.add("… und " + n + " weitere"); }
                send(topic, "Änderungen im Stundenplan\n" + String.join("\n", out));
            }
        }

        boolean morning = isMorningRun(System.getenv("SCHEDULE"), today);
        if (test || morning) {
            List<Event> td = events.stream().filter(x -> x.date().equals(today)).toList();
            if (td.isEmpty()) {
                if (test) send(topic, "Test: Heute keine Termine im Plan.");
                return;
            }
            StringBuilder sb = new StringBuilder("Heute: " + td.size() + " Termine · "
                    + td.get(0).start() + "–" + td.get(td.size() - 1).end() + " Uhr");
            for (Event x : td)
                sb.append("\n").append(x.start()).append("–").append(x.end()).append(" ")
                        .append(x.type()).append(" ").append(x.title())
                        .append(x.room() != null ? " (" + x.room() + ")" : "");
            send(topic, sb.toString());
        }
    }

    // GitHub startet geplante Läufe oft deutlich verspätet. Deshalb zählt nicht die tatsächliche Uhrzeit,
    // sondern welcher der beiden Crons gemeint war: der, dessen geplanter Zeitpunkt heute 6:30 Uhr in Berlin ist
    // (je nach Winter-/Sommerzeit 5:30 oder 4:30 UTC). Der andere Cron wird ignoriert, so kommt nur eine Nachricht.
    static boolean isMorningRun(String schedule, LocalDate today) {
        Integer utcHour = schedule == null ? null : MORNING_CRONS.get(schedule);
        if (utcHour == null) return false;
        ZonedDateTime planned = ZonedDateTime.of(today, LocalTime.of(utcHour, 30), ZoneOffset.UTC).withZoneSameInstant(BERLIN);
        return planned.getHour() == 6 && planned.toLocalDate().equals(today);
    }

    static void send(String topic, String body) {
        try {
            HttpRequest r = HttpRequest.newBuilder(URI.create("https://ntfy.sh/" + topic)).timeout(java.time.Duration.ofSeconds(20))
                    .header("Title", "Stundenplan").header("Tags", "calendar").header("Click", LIVE)
                    .POST(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
            HTTP.send(r, HttpResponse.BodyHandlers.discarding());
        } catch (Exception e) { System.err.println("ntfy: " + e); }
    }
}