/**
 * Cerberus Copyright (C) 2013 - 2026 cerberustesting
 * DO NOT ALTER OR REMOVE COPYRIGHT NOTICES OR THIS FILE HEADER.
 *
 * This file is part of Cerberus.
 *
 * Cerberus is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * Cerberus is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with Cerberus.  If not, see <http://www.gnu.org/licenses/>.
 */
package org.cerberus.core.mcpdelta.read;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.cerberus.core.mcpdelta.Context;
import org.cerberus.core.mcpdelta.db.Db;
import org.cerberus.core.mcpdelta.db.Db.Row;
import org.cerberus.core.mcpdelta.store.DbResolver;
import org.cerberus.core.mcpdelta.store.Index;
import org.cerberus.core.mcpdelta.util.Text;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Executions read the way a tester reads a report: the verdict, the path to the failure, the failing line
 * with the values it really used (and as written), what the page or the service contained instead, the files
 * of that line, and the last time it passed. Passing steps fold into one line.
 */
public final class ExecutionReader {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss").withZone(ZoneId.systemDefault());
    private static final List<String> NOT_FOUND = List.of("could not find", "not found", "no such element", "unable to locate",
            "not present", "is not visible", "not visible on", "not clickable", "element not");
    /** Placeholders the engine sometimes leaves unreplaced in its messages. */
    private static final Pattern NOISE = Pattern.compile("\\s*%(MESSAGE|DETAIL|MES)%\\s*");
    private static final Pattern NOT_EQUAL = Pattern.compile("(?s)'(.*)' is not equal to '(.*)'");
    private static final ObjectMapper JSON = new ObjectMapper();
    /** Bad executions whose failure is analysed in detail in a tag summary; the others are grouped by their message. */
    private static final int ANALYSED = 80;
    /** Characters a tag summary takes by default before it names what is left. */
    public static final int TAG_ROOM = 24_000;

    private final Context ctx;

    public ExecutionReader(Context ctx) {
        this.ctx = ctx;
    }

    /** One execution, folded unless {@code full}. */
    public String execution(String id, boolean full) {
        return execution(id, full, Integer.MAX_VALUE);
    }

    /**
     * "run:&lt;id&gt;" folded (values cut short, said so), "run:&lt;id&gt; props=a,b" those properties of the run in full,
     * {@code full}: every line, message and value whole, within {@code room} characters (what does not fit is named).
     */
    public String execution(String ref, boolean full, int room) {
        String[] parts = ref.trim().split("\\s+", 2);
        long exeId;
        try {
            exeId = Long.parseLong(parts[0].replace("#", "").trim());
        } catch (NumberFormatException e) {
            return "!! run:<execution id> [props=name,name], got '" + ref + "'";
        }
        String rest = parts.length > 1 ? parts[1].trim() : "";
        if (rest.toLowerCase(Locale.ROOT).startsWith("props=") || rest.toLowerCase(Locale.ROOT).startsWith("prop=")) {
            List<String> names = new ArrayList<>();
            for (String n : rest.substring(rest.indexOf('=') + 1).split(",")) {
                if (!n.isBlank()) {
                    names.add(n.trim());
                }
            }
            return ctx.db.read(c -> properties(c, exeId, names));
        }
        return ctx.db.read(c -> render(c, exeId, full, room));
    }

    /** The named properties of a run, whole (Cerberus has already hidden its secrets in them). */
    private String properties(Connection c, long id, List<String> names) throws SQLException {
        Row e = Db.one(c, "SELECT ID, Test, TestCase, ControlStatus FROM testcaseexecution WHERE ID=?", id);
        if (e == null) {
            return "!! execution " + id + " does not exist";
        }
        StringBuilder sb = new StringBuilder("#").append(id).append(' ').append(e.s("Test")).append('/').append(e.s("TestCase"))
                .append(' ').append(e.s("ControlStatus")).append(" · properties in full\n");
        List<Row> data = Db.query(c, "SELECT Property, `Index`, Value, RC, RMessage FROM testcaseexecutiondata WHERE ID=? ORDER BY Property, `Index`", id);
        List<String> missing = new ArrayList<>();
        for (String n : names) {
            List<Row> found = data.stream().filter(r -> r.s("Property").equalsIgnoreCase(n)).toList();
            if (found.isEmpty()) {
                missing.add(n);
            }
            for (Row r : found) {
                sb.append(propLine(r, true)).append('\n');
            }
        }
        if (!missing.isEmpty()) {
            List<String> all = data.stream().map(r -> r.s("Property")).distinct().toList();
            sb.append("!! not in this run: ").append(String.join(", ", missing)).append(" — its properties: ")
                    .append(String.join(", ", all)).append('\n');
        }
        return masked(sb.toString(), data);
    }

    /**
     * The text with the values of the run's secret properties replaced by ***: the engine repeats a value in the messages
     * of the actions that compute or use it ("Property 'API_TOKEN' has been calculated with value '…'"). A value is
     * replaced where it stands as a whole, never inside a longer word.
     */
    public static String masked(String text, List<Row> data) {
        String out = text;
        for (Row r : data) {
            String v = r.s("Value");
            boolean secret = org.cerberus.core.mcpdelta.entity.Spec.secretName(r.s("Property")) || org.cerberus.core.mcpdelta.entity.Spec.secretValue(v);
            if (secret && v.length() >= 4 && !v.equals("***")) {
                out = Pattern.compile("(?<![A-Za-z0-9])" + Pattern.quote(v) + "(?![A-Za-z0-9])").matcher(out).replaceAll("***");
            }
        }
        return out;
    }

    /** "name = value" for a run's property; a value on several lines keeps them, indented. */
    private static String propLine(Row r, boolean whole) {
        // Cerberus hides the values it knows are secret; a property whose name says it is one is hidden here too.
        String v = org.cerberus.core.mcpdelta.entity.Spec.secretName(r.s("Property")) && !r.s("Value").isEmpty() ? "*** (hidden by its name)"
                : org.cerberus.core.mcpdelta.entity.Spec.secretValue(r.s("Value")) ? "*** (hidden: looks like a credential)" : r.s("Value");
        String value = whole ? v.replace("\n", "\n    ") : Text.truncate(Text.oneLine(v), 40);
        String rc = isBad(r.s("RC")) ? " (" + r.s("RC") + ": " + (whole ? clean(r.s("RMessage")) : Text.truncate(clean(r.s("RMessage")), 160)) + ")" : "";
        return whole ? "  " + r.s("Property") + (r.i("Index") > 1 ? "[" + r.s("Index") + "]" : "") + " = " + value + rc : r.s("Property") + "=" + value + rc;
    }

    private String render(Connection c, long id, boolean full, int room) throws SQLException {
        Row e = Db.one(c, "SELECT * FROM testcaseexecution WHERE ID=?", id);
        if (e == null) {
            return "!! execution " + id + " does not exist";
        }
        StringBuilder sb = new StringBuilder();
        sb.append('#').append(id).append(' ').append(e.s("Test")).append('/').append(e.s("TestCase")).append(' ')
                .append(e.s("ControlStatus")).append(" · ").append(e.s("Environment")).append('/').append(e.s("Country"))
                .append(" · ").append((e.s("robot") + " " + e.s("Browser")).isBlank() ? "" : (e.s("robot") + " " + e.s("Browser")).trim() + " · ")
                .append(time(e.s("Start"))).append(" · ").append(duration(e)).append(" · tag ").append(e.s("Tag")).append('\n');
        String control = clean(e.s("ControlMessage"));
        if (!control.isBlank()) {
            sb.append(full ? control : Text.truncate(control, 220)).append('\n');
        }
        Details d = details(c, id);
        boolean failed = isBad(e.s("ControlStatus"));
        if (failed) {
            String last = lastOk(c, e);
            if (!last.isEmpty()) {
                sb.append(last).append('\n');
            }
            if (!d.hasBadLine()) {
                // Nothing failed inside a step: the execution itself could not run (robot, environment, a property).
                String why = cause(control);
                if (why != null) {
                    sb.append("↳ ").append(why).append('\n');
                }
            }
        }
        Map<String, Row> stepDefs = new LinkedHashMap<>();
        for (Row s : Db.query(c, "SELECT StepId, IsUsingLibraryStep, LibraryStepTest, LibraryStepTestcase, LibraryStepStepId FROM testcasestep"
                + " WHERE Test=? AND Testcase=?", e.s("Test"), e.s("TestCase"))) {
            stepDefs.put(s.s("StepId"), s);
        }
        DbResolver resolver = new DbResolver(c, ctx.catalog);
        Set<String> shown = new HashSet<>();
        List<Row> passing = new ArrayList<>();
        for (Row s : d.steps) {
            String stepKey = s.s("Step") + "/" + s.s("index");
            // Cerberus can leave a step OK when one of its actions failed: look at what is inside it.
            boolean failing = !"OK".equals(s.s("ReturnCode")) || hasBad(d, stepKey);
            if (!failing && !full) {
                passing.add(s);
                continue;
            }
            fold(sb, passing);
            sb.append("step ").append(stepNo(s)).append(": ").append(Text.oneLine(s.s("Description"))).append("  ")
                    .append(failing && "OK".equals(s.s("ReturnCode")) ? worst(d, stepKey) : s.s("ReturnCode"));
            String stepMessage = clean(s.s("ReturnMessage"));
            if (failing && !stepMessage.isBlank() && !stepMessage.equals(control)) {
                sb.append(" — ").append(full ? stepMessage : Text.truncate(stepMessage, 120));
            }
            sb.append('\n');
            String library = library(c, resolver, stepDefs.get(s.s("Step")));
            if (library != null && failing) {
                sb.append("  ↳ ").append(library).append('\n');
            }
            for (Row a : d.actions.getOrDefault(stepKey, List.of())) {
                boolean bad = isBad(a.s("ReturnCode"));
                List<Row> controls = d.controls.getOrDefault(stepKey + "/" + a.s("Sequence"), List.of());
                boolean controlBad = controls.stream().anyMatch(ct -> isBad(ct.s("ReturnCode")));
                sb.append("  ").append(line(a, "Action", full)).append("  ").append(a.s("ReturnCode")).append(took(a, bad));
                if (bad || full) {
                    message(sb, a.s("ReturnMessage"), bad, full);
                }
                sb.append('\n');
                String level = level(e, a, null);
                if ("callService".equals(a.s("Action")) && (bad || controlBad || full)) {
                    String call = serviceCall(d.files(level), full, shown);
                    if (call != null) {
                        sb.append("    ↳ ").append(call).append('\n');
                    }
                }
                if (bad) {
                    hints(sb, d, e, a, null, "    ");
                    asWritten(sb, a, "Action", "    ");
                }
                if (bad || full) {
                    files(sb, d.files(level), shown, "    ");
                }
                for (Row ct : controls) {
                    boolean cbad = isBad(ct.s("ReturnCode"));
                    sb.append("    ").append(line(ct, "Control", full)).append("  ").append(ct.s("ReturnCode")).append(took(ct, cbad));
                    if (cbad || full) {
                        message(sb, ct.s("ReturnMessage"), cbad, full);
                    }
                    sb.append('\n');
                    if (cbad) {
                        hints(sb, d, e, a, ct, "      ");
                        asWritten(sb, ct, "Control", "      ");
                    }
                    if (cbad || full) {
                        files(sb, d.files(level(e, a, ct)), shown, "      ");
                    }
                }
            }
        }
        fold(sb, passing);
        if (!d.data.isEmpty() && !full) {
            boolean cut = d.data.stream().anyMatch(r -> Text.oneLine(r.s("Value")).length() > 40 || clean(r.s("RMessage")).length() > 160);
            sb.append("properties: ").append(d.data.stream().map(r -> propLine(r, false)).collect(Collectors.joining(", "))).append('\n');
            if (cut) {
                sb.append("(values cut at 40 characters: read \"run:").append(id).append(" props=<name>,<name>\" for some in full, or full:true for all)\n");
            }
        } else if (!d.data.isEmpty()) {
            sb.append("properties:\n");
            List<String> left = new ArrayList<>();
            for (Row r : d.data) {
                String l = propLine(r, true);
                if (sb.length() + l.length() > room) {
                    left.add(r.s("Property"));
                } else {
                    sb.append(l).append('\n');
                }
            }
            if (!left.isEmpty()) {
                sb.append("  … ").append(left.size()).append(" more beyond the reading budget: read \"run:").append(id).append(" props=")
                        .append(String.join(",", left.stream().limit(30).toList())).append("\"").append(left.size() > 30 ? " (and the rest)" : "")
                        .append(" or raise budget\n");
            }
        }
        if (failed) {
            String console = console(d);
            if (console != null) {
                sb.append(console).append('\n');
            }
        }
        // The files not shown under their line: the execution's logs first; the rest are counted (full:true lists them).
        List<String> files = new ArrayList<>();
        int hidden = 0;
        for (Row f : d.files) {
            if (shown.contains(f.s("ID"))) {
                continue;
            }
            String low = f.s("FileDesc").toLowerCase(Locale.ROOT);
            if (full || f.s("Level").isEmpty() && low.contains("log")) {
                files.add("file:" + f.s("ID") + " " + f.s("FileDesc") + (f.s("Level").isEmpty() ? "" : " (" + f.s("Level") + ")"));
            } else {
                hidden++;
            }
        }
        if (!files.isEmpty() || hidden > 0) {
            sb.append("files: ").append(String.join(" · ", files)).append(hidden > 0 ? (files.isEmpty() ? "" : " · ") + hidden + " more (full:true lists them)" : "")
                    .append("\n(read file:<id> — a text file or log, a page source as outline or raw, a screenshot as an image)\n");
        }
        return masked(sb.toString(), d.data);
    }

    /** Passing steps in a row, one line when there are several: they only say the path went through. */
    private static void fold(StringBuilder sb, List<Row> passing) {
        if (passing.size() >= 3) {
            Row first = passing.get(0);
            Row last = passing.get(passing.size() - 1);
            sb.append("steps ").append(stepNo(first)).append("–").append(stepNo(last)).append(": ").append(passing.size()).append(" passed  OK  (")
                    .append(Text.truncate(Text.oneLine(first.s("Description")), 40)).append(" … ")
                    .append(Text.truncate(Text.oneLine(last.s("Description")), 40)).append(")\n");
        } else {
            for (Row s : passing) {
                sb.append("step ").append(stepNo(s)).append(": ").append(Text.oneLine(s.s("Description"))).append("  ").append(s.s("ReturnCode")).append('\n');
            }
        }
        passing.clear();
    }

    private static String stepNo(Row s) {
        return s.s("Sort") + (s.i("index") > 1 ? "." + s.s("index") : "");
    }

    /** Where the lines of a step that uses a library step live: that is where they are fixed. */
    private static String library(Connection c, DbResolver resolver, Row def) throws SQLException {
        if (def == null || def.i("IsUsingLibraryStep") != 1) {
            return null;
        }
        String lib = def.s("LibraryStepTest") + "/" + def.s("LibraryStepTestcase");
        Integer pos = resolver.stepPosition(def.s("LibraryStepTest"), def.s("LibraryStepTestcase"), def.i("LibraryStepStepId"));
        Row used = Db.one(c, "SELECT COUNT(DISTINCT Test, Testcase) n FROM testcasestep WHERE IsUsingLibraryStep=1 AND LibraryStepTest=?"
                + " AND LibraryStepTestcase=? AND LibraryStepStepId=?", def.s("LibraryStepTest"), def.s("LibraryStepTestcase"), def.i("LibraryStepStepId"));
        int n = used == null ? 0 : used.i("n");
        return "these lines come from library step " + lib + "#" + (pos == null ? "?" : pos) + ": fix them in " + lib
                + (n > 1 ? " (used by " + n + " testcases: a fix there applies to all of them)" : "");
    }

    /** How long a failing line took, when it is long enough to matter (a wait that ran to its timeout). */
    private static String took(Row r, boolean bad) {
        if (!bad) {
            return "";
        }
        // StartLong/EndLong are yyyyMMddHHmmssSSS, not instants: the timestamps give the duration.
        Long start = epoch(r.s("Start"));
        Long end = epoch(r.s("End"));
        long ms = start == null || end == null ? 0 : end - start;
        return ms >= 2000 && ms < 3_600_000 ? String.format(Locale.ROOT, " after %.1fs", ms / 1000.0) : "";
    }

    /** The line as written in the testcase, when the engine used other values (properties, variables): what to edit. */
    private static void asWritten(StringBuilder sb, Row r, String nameColumn, String indent) {
        List<String> init = new ArrayList<>(List.of(r.s("Value1Init"), r.s("Value2Init"), r.s("Value3Init")));
        boolean differs = false;
        for (int i = 0; i < 3; i++) {
            String written = init.get(i);
            String used = r.s("Value" + (i + 1));
            if (!written.isEmpty() && !written.equals(used)) {
                differs = true;
            }
        }
        if (!differs) {
            return;
        }
        while (!init.isEmpty() && init.get(init.size() - 1).isEmpty()) {
            init.remove(init.size() - 1);
        }
        StringBuilder w = new StringBuilder(r.s(nameColumn));
        for (String v : init) {
            w.append(' ').append(Text.quote(Text.truncate(v, 120)));
        }
        sb.append(indent).append("↳ as written in the testcase: ").append(w).append('\n');
    }

    /** The files of one line (its screenshot, its page source), listed once. */
    private static void files(StringBuilder sb, List<Row> files, Set<String> shown, String indent) {
        List<String> out = new ArrayList<>();
        for (Row f : files) {
            if (shown.add(f.s("ID"))) {
                out.add("file:" + f.s("ID") + " " + f.s("FileDesc").toLowerCase(Locale.ROOT));
            }
        }
        if (!out.isEmpty()) {
            sb.append(indent).append("↳ files: ").append(String.join(" · ", out)).append('\n');
        }
    }

    /**
     * A service call in one line: what was called and what came back (status, type, time, the start of the body),
     * with the files that hold it whole.
     */
    private String serviceCall(List<Row> files, boolean full, Set<String> shown) {
        Row call = null;
        List<String> ids = new ArrayList<>();
        for (Row f : files) {
            String desc = f.s("FileDesc");
            if (desc.equalsIgnoreCase("Service Call")) {
                call = f;
            }
            if (desc.equalsIgnoreCase("Service Call") || desc.equalsIgnoreCase("Request") || desc.equalsIgnoreCase("Response")) {
                ids.add("file:" + f.s("ID") + " " + desc.toLowerCase(Locale.ROOT));
                shown.add(f.s("ID"));
            }
        }
        if (call == null) {
            return ids.isEmpty() ? null : "service files: " + String.join(" · ", ids);
        }
        StringBuilder sb = new StringBuilder();
        try {
            Path p = Path.of(ctx.config.mediaDir, call.s("Filename"));
            if (!Files.exists(p) || Files.size(p) > 20_000_000) {
                return "service files: " + String.join(" · ", ids);
            }
            JsonNode n = JSON.readTree(Files.readString(p, StandardCharsets.UTF_8));
            JsonNode rq = n.path("Request");
            JsonNode rs = n.path("Response");
            String method = rq.path("HTTP-Method").asText("");
            String url = rq.path("CalledURL").asText("");
            int code = rs.path("HTTP-ReturnCode").asInt(0);
            sb.append((method + " " + url).trim());
            if (code > 0) {
                sb.append(" → HTTP ").append(code);
            }
            String type = rs.path("HTTP-ResponseContentType").asText("");
            if (!type.isEmpty()) {
                sb.append(" · ").append(type);
            }
            if (rs.path("timings").has("durationMs")) {
                sb.append(" · ").append(rs.path("timings").path("durationMs").asLong()).append(" ms");
            }
            String body = rs.path("HTTP-ResponseBody").asText("");
            if (!body.isEmpty()) {
                sb.append(" · body ").append(body.length()).append(" chars: ").append(Text.quote(Text.truncate(Text.oneLine(body).replaceAll("\\s+", " "),
                        full ? 1500 : 220)));
            }
            String meaning = httpMeaning(code);
            if (meaning != null) {
                sb.append("\n      ↳ ").append(meaning);
            }
        } catch (IOException | RuntimeException ex) {
            sb.setLength(0);
            sb.append("service call recorded");
        }
        return sb.append(" (").append(String.join(" · ", ids)).append(")").toString();
    }

    private static String httpMeaning(int code) {
        if (code >= 500) {
            return "the service failed on its side (HTTP " + code + "): its logs or its data, not the request's syntax";
        }
        if (code == 404) {
            return "this path does not exist on this environment: check the service path and the environment's URL (read service:<name>, targets)";
        }
        if (code == 401 || code == 403) {
            return "refused for its credentials (HTTP " + code + "): the service's authentication or token";
        }
        if (code >= 400) {
            return "the service refused the request (HTTP " + code + "): its body, parameters or headers — the response body says why";
        }
        return null;
    }

    /** What the browser reported as errors during the run: an application's own JavaScript failure explains many. */
    private String console(Details d) {
        for (Row f : d.files) {
            if (!f.s("FileDesc").equalsIgnoreCase("Console Log")) {
                continue;
            }
            try {
                Path p = Path.of(ctx.config.mediaDir, f.s("Filename"));
                if (!Files.exists(p) || Files.size(p) > 5_000_000) {
                    return null;
                }
                List<String> severe = new ArrayList<>();
                for (String l : Files.readAllLines(p, StandardCharsets.UTF_8)) {
                    if (l.contains(" SEVERE ")) {
                        severe.add(l.substring(l.indexOf(" SEVERE ") + 8).trim());
                    }
                }
                if (severe.isEmpty()) {
                    return null;
                }
                return "console: " + severe.size() + " browser error(s) — first: " + Text.quote(Text.truncate(severe.get(0), 200)) + " (file:" + f.s("ID") + ")";
            } catch (IOException | RuntimeException ex) {
                return null;
            }
        }
        return null;
    }

    /**
     * The last time this testcase passed on the same target, and whether the testcase changed since: a regression of
     * the same testcase version comes from the application, its data or the environment, not from the testcase.
     */
    private String lastOk(Connection c, Row e) throws SQLException {
        String target = e.s("Environment") + "/" + e.s("Country");
        Row ok = Db.one(c, "SELECT ID, Start, TestCaseVersion FROM testcaseexecution WHERE Test=? AND TestCase=? AND Environment=? AND Country=?"
                + " AND ControlStatus='OK' AND ID<? ORDER BY ID DESC LIMIT 1", e.s("Test"), e.s("TestCase"), e.s("Environment"), e.s("Country"), e.l("ID"));
        if (ok == null) {
            Row other = Db.one(c, "SELECT ID, Environment, Country, Start FROM testcaseexecution WHERE Test=? AND TestCase=? AND ControlStatus='OK'"
                    + " AND ID<? ORDER BY ID DESC LIMIT 1", e.s("Test"), e.s("TestCase"), e.l("ID"));
            return "never passed on " + target + (other == null ? " (nor on any other target)"
                    : "; last OK elsewhere: #" + other.s("ID") + " " + other.s("Environment") + "/" + other.s("Country") + " " + time(other.s("Start")));
        }
        String now = e.s("TestCaseVersion");
        String then = ok.s("TestCaseVersion");
        String versions = now.isEmpty() || then.isEmpty() ? ""
                : now.equals(then) ? " · same testcase version (v" + now + "): what changed is the application, its data, the environment or a library step"
                : " · it passed with testcase v" + then + ", this run used v" + now + ": the testcase changed in between";
        return "last OK on " + target + ": #" + ok.s("ID") + " " + time(ok.s("Start")) + versions + " (compare: read run:" + ok.s("ID") + ")";
    }

    /** Why an execution failed: a cause key shared by identical failures, the text, and where it sits. */
    private record Failure(String cause, String text, String where) {
    }

    private Failure failure(Connection c, long id) throws SQLException {
        String line = failureLine(c, id);
        if (line.startsWith("step ")) {
            int dot = line.indexOf(" · ");
            String where = line.substring(0, dot);
            String text = line.substring(dot + 3);
            // Same line, same message: same cause, wherever it sits. Expected values may differ ("1", "2").
            String cause = text.replaceAll("\"[^\"]*\"(?=[^→]*→)", "\"\"").replaceAll("[0-9]+", "#");
            return new Failure(cause, text, where);
        }
        return new Failure(line.replaceAll("[0-9]+", "#"), line, "");
    }

    /**
     * A one-line verdict for run and tag summaries: the failing line, its message and the best hint, where its lines
     * live when they come from a library step, and how many more lines failed after it.
     */
    public String failureLine(Connection c, long id) throws SQLException {
        Row e = Db.one(c, "SELECT * FROM testcaseexecution WHERE ID=?", id);
        if (e == null) {
            return "";
        }
        Details d = details(c, id);
        String first = null;
        int more = 0;
        for (Row s : d.steps) {
            String stepKey = s.s("Step") + "/" + s.s("index");
            for (Row a : d.actions.getOrDefault(stepKey, List.of())) {
                List<Row> failing = new ArrayList<>();
                if (isBad(a.s("ReturnCode"))) {
                    failing.add(a);
                }
                for (Row ct : d.controls.getOrDefault(stepKey + "/" + a.s("Sequence"), List.of())) {
                    if (isBad(ct.s("ReturnCode"))) {
                        failing.add(ct);
                    }
                }
                for (Row f : failing) {
                    if (first != null) {
                        more++;
                        continue;
                    }
                    boolean control = f != a;
                    StringBuilder sb = new StringBuilder("step ").append(s.s("Sort")).append(" · ")
                            .append(line(f, control ? "Control" : "Action")).append(" → ")
                            .append(Text.truncate(clean(f.s("ReturnMessage")), 140));
                    StringBuilder h = new StringBuilder();
                    hints(h, d, e, a, control ? f : null, "");
                    if ("callService".equals(a.s("Action"))) {
                        String code = httpCode(d.files(level(e, a, null)));
                        if (code != null) {
                            h.append("↳ the service answered HTTP ").append(code).append('\n');
                        }
                    }
                    if (h.length() > 0) {
                        sb.append(" ").append(h.toString().trim().replace("\n", " "));
                    }
                    Row def = Db.one(c, "SELECT StepId, IsUsingLibraryStep, LibraryStepTest, LibraryStepTestcase, LibraryStepStepId FROM testcasestep"
                            + " WHERE Test=? AND Testcase=? AND StepId=?", e.s("Test"), e.s("TestCase"), s.s("Step"));
                    if (def != null && def.i("IsUsingLibraryStep") == 1) {
                        sb.append(" · in library ").append(def.s("LibraryStepTest")).append('/').append(def.s("LibraryStepTestcase"));
                    }
                    first = sb.toString();
                }
            }
        }
        if (first != null) {
            return masked(first + (more > 0 ? " · +" + more + " more failing line" + (more > 1 ? "s" : "") + " (read run:" + id + ")" : ""), d.data);
        }
        String control = Text.truncate(clean(e.s("ControlMessage")), 200);
        String why = cause(control);
        return masked(control + (why == null ? "" : " ↳ " + why), d.data);
    }

    private String httpCode(List<Row> files) {
        for (Row f : files) {
            if (f.s("FileDesc").equalsIgnoreCase("Service Call")) {
                try {
                    Path p = Path.of(ctx.config.mediaDir, f.s("Filename"));
                    if (Files.exists(p) && Files.size(p) < 20_000_000) {
                        int code = JSON.readTree(Files.readString(p, StandardCharsets.UTF_8)).path("Response").path("HTTP-ReturnCode").asInt(0);
                        return code > 0 ? String.valueOf(code) : null;
                    }
                } catch (IOException | RuntimeException ex) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Executions of a tag, with the queue state: what a campaign or a run produced. */
    public String tag(String tag, boolean full) {
        return tag(tag, full, TAG_ROOM);
    }

    /**
     * "tag:&lt;tag&gt;" the summary (failures grouped by cause); "tag:&lt;tag&gt; status=KO [from=N]" the executions of
     * that status one per line, page by page. Within {@code room} characters: what does not fit is named with the
     * read that gives it.
     */
    public String tag(String ref, boolean full, int room) {
        Matcher m = Pattern.compile("^(.*?)((?:\\s+(?:status|from)=\\S+)*)\\s*$").matcher(ref.trim());
        String tag = ref.trim();
        String status = null;
        int from = 1;
        if (m.matches() && !m.group(2).isBlank()) {
            tag = m.group(1).trim();
            for (String tok : m.group(2).trim().split("\\s+")) {
                String v = tok.substring(tok.indexOf('=') + 1);
                if (tok.startsWith("status=")) {
                    status = v.toUpperCase(Locale.ROOT);
                } else {
                    from = Math.max(1, parseInt(v, 1));
                }
            }
        }
        String theTag = tag;
        String theStatus = status;
        int theFrom = from;
        return ctx.db.read(c -> {
            // The latest execution of each testcase: a testcase run again under the same tag (a retry) shows once.
            List<Row> exes = Db.query(c, "SELECT e.ID, e.Test, e.TestCase, e.Environment, e.Country, e.ControlStatus, e.ControlMessage, e.Start, e.End"
                    + " FROM testcaseexecution e JOIN (SELECT MAX(ID) mx FROM testcaseexecution WHERE Tag=? GROUP BY Test, TestCase, Country, Environment) m"
                    + " ON m.mx=e.ID ORDER BY e.ID", theTag);
            List<Row> queue = Db.query(c, "SELECT State, COUNT(*) n FROM testcaseexecutionqueue q WHERE Tag=? AND q.ID=(SELECT MAX(q2.ID)"
                    + " FROM testcaseexecutionqueue q2 WHERE q2.Tag=q.Tag AND q2.Test=q.Test AND q2.TestCase=q.TestCase AND q2.Country=q.Country"
                    + " AND q2.Environment=q.Environment) GROUP BY State", theTag);
            // A queue entry in ERROR whose execution did start is not a failure to run: the queue stops waiting for the
            // engine after cerberus_queueexecution_timeout (10 min by default) while the execution goes on. It is
            // followed by its execution; only an entry whose execution never ran a step is an error of the queue.
            List<Row> queueErrors = Db.query(c, "SELECT q.ID, q.Test, q.TestCase, q.Comment FROM testcaseexecutionqueue q WHERE q.Tag=? AND q.State='ERROR'"
                    + " AND NOT " + STARTED + " AND q.ID=(SELECT MAX(q2.ID) FROM testcaseexecutionqueue q2 WHERE q2.Tag=q.Tag AND q2.Test=q.Test"
                    + " AND q2.TestCase=q.TestCase AND q2.Country=q.Country AND q2.Environment=q.Environment)", theTag);
            List<Row> detached = Db.query(c, "SELECT q.ExeID FROM testcaseexecutionqueue q WHERE q.Tag=? AND q.State='ERROR' AND " + STARTED, theTag);
            // An execution row left in PE by an engine error, whose queue entry failed, is not running.
            exes.removeIf(r -> "PE".equals(r.s("ControlStatus")) && queueErrors.stream().anyMatch(
                    q -> q.s("Test").equals(r.s("Test")) && q.s("TestCase").equals(r.s("TestCase"))));
            if (exes.isEmpty() && queue.isEmpty()) {
                return "!! tag " + theTag + " has no execution and nothing in the queue";
            }
            if (theStatus != null) {
                return byStatus(c, theTag, exes, queueErrors, theStatus, theFrom, room);
            }
            String summary = summarize(c, theTag, exes, queue, queueErrors, full, room);
            if (!detached.isEmpty()) {
                summary += "note: the Cerberus queue stopped waiting for " + detached.stream().map(r -> "#" + r.s("ExeID")).collect(Collectors.joining(", "))
                        + " after its timeout (parameter cerberus_queueexecution_timeout, 10 min by default) and marks it ERROR, but the"
                        + " execution goes on: its own status is the one shown here\n";
            }
            return summary;
        });
    }

    /** The executions of a tag with one status, one line each with why, page by page. */
    private String byStatus(Connection c, String tag, List<Row> exes, List<Row> queueErrors, String status, int from, int room) throws SQLException {
        List<String> lines = new ArrayList<>();
        if (status.equals("ERROR") || status.equals("QUEUE")) {
            for (Row q : queueErrors) {
                lines.add("ERR " + q.s("Test") + "/" + q.s("TestCase") + " not executed (queue " + q.s("ID") + "): " + Text.truncate(Text.oneLine(q.s("Comment")), 200));
            }
        }
        List<Row> chosen = exes.stream().filter(r -> status.equals("ALL") || status.equals(r.s("ControlStatus"))
                || status.equals("FAILED") && isBad(r.s("ControlStatus"))).toList();
        StringBuilder sb = new StringBuilder();
        int total = chosen.size() + lines.size();
        int i = 0;
        int shownUntil = 0;
        for (Row r : chosen) {
            i++;
            if (i < from) {
                continue;
            }
            String why = isBad(r.s("ControlStatus")) ? "  " + failureLine(c, r.l("ID")) : "";
            String l = String.format("%-3s", r.s("ControlStatus")) + " " + r.s("Test") + "/" + r.s("TestCase") + " #" + r.s("ID") + " "
                    + r.s("Environment") + "/" + r.s("Country") + why;
            if (sb.length() + l.length() > room) {
                break;
            }
            sb.append(l).append('\n');
            shownUntil = i;
        }
        for (String l : lines) {
            sb.append(l).append('\n');
        }
        StringBuilder head = new StringBuilder("tag ").append(tag).append(" · ").append(total).append(" with status ").append(status);
        if (from > 1 || shownUntil < chosen.size()) {
            head.append(" · ").append(from).append("–").append(shownUntil);
        }
        head.append('\n');
        if (shownUntil < chosen.size()) {
            sb.append("… ").append(chosen.size() - shownUntil).append(" more: read \"tag:").append(tag).append(" status=").append(status)
                    .append(" from=").append(shownUntil + 1).append("\"\n");
        }
        return chosen.isEmpty() && lines.isEmpty() ? "tag " + tag + " has no execution with status " + status
                + " (statuses: OK KO FA NA CA PE NE, FAILED for KO+FA+NA+CA, ALL, ERROR for queue errors)" : head.toString() + sb;
    }

    /** SQL, for a queue entry q: its execution ran at least one step (the engine took it, whatever the queue says since). */
    public static final String STARTED = "EXISTS (SELECT 1 FROM testcasestepexecution s WHERE s.ID=q.ExeID AND q.ExeID>0)";

    /**
     * SQL, for the latest queue entry q of a testcase in a tag: nothing more will happen to it. An ERROR entry whose
     * execution started is finished when its execution is (or when the execution has shown no activity for 30 minutes:
     * an engine that died mid-run leaves it PE forever).
     */
    public static final String FINISHED = "(q.State IN ('DONE','CANCELLED') OR q.State='ERROR' AND (NOT " + STARTED
            + " OR (SELECT e.ControlStatus FROM testcaseexecution e WHERE e.ID=q.ExeID)<>'PE'"
            + " OR (SELECT GREATEST(e.Start, COALESCE(MAX(a.Start), e.Start)) FROM testcaseexecution e LEFT JOIN testcasestepactionexecution a"
            + " ON a.ID=e.ID WHERE e.ID=q.ExeID GROUP BY e.ID, e.Start) < NOW() - INTERVAL 30 MINUTE))";

    /**
     * Where the executions of a tag still running are: the step under way, how long it has run, and how long the same
     * testcase usually takes — so a long run is followed knowingly, not by blind waiting.
     */
    public String progress(String tag) {
        return ctx.db.read(c -> {
            StringBuilder sb = new StringBuilder();
            List<Row> running = Db.query(c, "SELECT e.ID, e.Test, e.TestCase, e.Environment, e.Country, e.Start FROM testcaseexecution e"
                    + " WHERE e.Tag=? AND e.ControlStatus='PE' ORDER BY e.ID", tag);
            int n = 0;
            for (Row e : running) {
                if (++n > 10) {
                    sb.append("  … ").append(running.size() - 10).append(" more running\n");
                    break;
                }
                Row step = Db.one(c, "SELECT Sort, `index`, Description FROM testcasestepexecution WHERE ID=? ORDER BY Start DESC, Sort DESC LIMIT 1", e.l("ID"));
                Row total = Db.one(c, "SELECT COUNT(*) n FROM testcasestep WHERE Test=? AND TestCase=?", e.s("Test"), e.s("TestCase"));
                Row usual = Db.one(c, "SELECT AVG(TIMESTAMPDIFF(SECOND, Start, End)) s FROM (SELECT Start, End FROM testcaseexecution"
                        + " WHERE Test=? AND TestCase=? AND Environment=? AND Country=? AND ControlStatus='OK' AND End>Start ORDER BY ID DESC LIMIT 3) x",
                        e.s("Test"), e.s("TestCase"), e.s("Environment"), e.s("Country"));
                Row ran = Db.one(c, "SELECT TIMESTAMPDIFF(SECOND, Start, NOW()) s FROM testcaseexecution WHERE ID=?", e.l("ID"));
                sb.append("  #").append(e.s("ID")).append(' ').append(e.s("Test")).append('/').append(e.s("TestCase")).append(" · ");
                if (step == null) {
                    sb.append("starting");
                } else {
                    sb.append("step ").append(step.s("Sort")).append(step.i("index") > 1 ? "." + step.s("index") : "")
                            .append(total == null || total.i("n") == 0 ? "" : "/" + total.s("n")).append(' ')
                            .append(Text.truncate(Text.oneLine(step.s("Description")), 70));
                }
                sb.append(" · ").append(seconds(ran == null ? 0 : ran.l("s"))).append(" so far");
                if (usual != null && !usual.s("s").isEmpty()) {
                    sb.append(" · usually ").append(seconds((long) Double.parseDouble(usual.s("s")))).append(" (last OK runs)");
                }
                sb.append('\n');
            }
            return sb.toString();
        });
    }

    private static String seconds(long s) {
        return s < 60 ? s + "s" : s / 60 + "m" + (s % 60 < 10 ? "0" : "") + s % 60 + "s";
    }

    public String summarize(Connection c, String tag, List<Row> exes, List<Row> queue, List<Row> queueErrors, boolean full) throws SQLException {
        return summarize(c, tag, exes, queue, queueErrors, full, TAG_ROOM);
    }

    public String summarize(Connection c, String tag, List<Row> exes, List<Row> queue, List<Row> queueErrors, boolean full, int room) throws SQLException {
        Map<String, Integer> counts = new LinkedHashMap<>();
        for (Row r : exes) {
            counts.merge(r.s("ControlStatus"), 1, Integer::sum);
        }
        StringBuilder sb = new StringBuilder("tag ").append(tag).append(" · ").append(exes.size()).append(" executions");
        if (!counts.isEmpty()) {
            sb.append(": ").append(counts.entrySet().stream().map(x -> x.getValue() + " " + x.getKey()).collect(Collectors.joining(", ")));
        }
        String pending = queue.stream().filter(q -> !List.of("DONE", "ERROR", "CANCELLED").contains(q.s("State")))
                .map(q -> q.s("n") + " " + q.s("State")).collect(Collectors.joining(", "));
        if (!pending.isEmpty()) {
            sb.append(" · queue: ").append(pending);
        }
        sb.append('\n');
        // Failures are grouped by cause: the same broken line in five testcases is one finding, not five.
        Map<String, List<String>> byCause = new LinkedHashMap<>();
        Map<String, String> causeText = new LinkedHashMap<>();
        List<String> passed = new ArrayList<>();
        Map<String, Integer> passedByFolder = new LinkedHashMap<>();
        List<String> other = new ArrayList<>();
        int analysed = 0;
        for (Row r : exes) {
            String status = r.s("ControlStatus");
            String who = r.s("Test") + "/" + r.s("TestCase") + " #" + r.s("ID");
            if ("OK".equals(status) && !full) {
                passed.add(who);
                passedByFolder.merge(r.s("Test"), 1, Integer::sum);
                continue;
            }
            if (!isBad(status) && !full) {
                other.add(status + " " + who);
                continue;
            }
            Failure f;
            if (analysed++ < ANALYSED) {
                f = failure(c, r.l("ID"));
            } else {
                // Beyond the first ones, grouped by the engine's message alone: a large campaign stays quick to read.
                String msg = Text.truncate(clean(r.s("ControlMessage")), 200);
                f = new Failure(msg.replaceAll("[0-9]+", "#"), msg, "");
            }
            String key = status + "\u0001" + f.cause;
            byCause.computeIfAbsent(key, k -> new ArrayList<>()).add(who + (f.where.isEmpty() ? "" : " " + f.where));
            causeText.putIfAbsent(key, f.text);
        }
        if (passed.size() > 30) {
            sb.append("OK  ×").append(passed.size()).append(": ").append(passedByFolder.entrySet().stream()
                    .map(x -> x.getKey() + " ×" + x.getValue()).collect(Collectors.joining(", ")))
                    .append(" (each: read \"tag:").append(tag).append(" status=OK\")\n");
        } else if (!passed.isEmpty()) {
            sb.append("OK  ").append(String.join(", ", passed)).append('\n');
        }
        int causes = 0;
        int left = 0;
        for (Map.Entry<String, List<String>> e : byCause.entrySet()) {
            if (sb.length() > room) {
                left += e.getValue().size();
                continue;
            }
            causes++;
            String status = e.getKey().substring(0, e.getKey().indexOf('\u0001'));
            List<String> who = e.getValue();
            sb.append(String.format("%-3s", status)).append(' ');
            if (who.size() == 1) {
                sb.append(who.get(0)).append("\n    ").append(causeText.get(e.getKey())).append('\n');
            } else {
                sb.append("×").append(who.size()).append(" same cause: ").append(causeText.get(e.getKey()))
                        .append("\n    in ").append(String.join(", ", who)).append('\n');
            }
        }
        if (left > 0) {
            sb.append("… ").append(left).append(" more failing executions (").append(byCause.size() - causes)
                    .append(" other causes) beyond this answer: read \"tag:").append(tag).append(" status=FAILED\" page by page\n");
        }
        for (String o : other) {
            sb.append(o).append('\n');
        }
        int q = 0;
        for (Row qe : queueErrors) {
            if (++q > 20) {
                sb.append("… ").append(queueErrors.size() - 20).append(" more not executed: read \"tag:").append(tag).append(" status=ERROR\"\n");
                break;
            }
            sb.append("ERR ").append(qe.s("Test")).append('/').append(qe.s("TestCase")).append(" not executed (queue ").append(qe.s("ID"))
                    .append("): ").append(Text.truncate(Text.oneLine(qe.s("Comment")), 160)).append('\n');
        }
        return sb.toString();
    }

    /**
     * The page the robot saved during an execution, as an outline. {@code ref} is "<exeId>" for the last
     * saved page, or "<exeId>#<n>" for the n-th.
     */
    public String page(String ref) {
        String r = ref.replace("#", " ").trim();
        String[] parts = r.split("\\s+");
        long exeId;
        try {
            exeId = Long.parseLong(parts[0]);
        } catch (NumberFormatException e) {
            return "!! page:<execution id>[#n], got '" + ref + "'";
        }
        return ctx.db.read(c -> {
            List<Row> pages = new ArrayList<>();
            for (Row f : Db.query(c, "SELECT Level, FileDesc, Filename FROM testcaseexecutionfile WHERE ExeID=? ORDER BY ID", exeId)) {
                if (f.s("FileDesc").toLowerCase(Locale.ROOT).contains("page source")) {
                    pages.add(f);
                }
            }
            if (pages.isEmpty()) {
                return "!! execution " + exeId + " saved no page (pages are saved on failure, or with shot=after on an action)";
            }
            int index = pages.size();
            if (parts.length > 1) {
                try {
                    index = Math.max(1, Math.min(pages.size(), Integer.parseInt(parts[1])));
                } catch (NumberFormatException ignored) {
                    // keep the last page
                }
            }
            Row f = pages.get(index - 1);
            Path p = Path.of(ctx.config.mediaDir, f.s("Filename"));
            String html;
            try {
                html = Files.readString(p, StandardCharsets.UTF_8);
            } catch (IOException e) {
                return "!! cannot read " + p;
            }
            return "page saved by #" + exeId + " at " + f.s("Level") + " (" + index + "/" + pages.size() + ")\n" + PageHints.outline(html, 120);
        });
    }

    /** Executions of a testcase, latest first: "runs:F/TC [limit=N] [before=&lt;id&gt;] [env=QA] [country=FR] [status=KO]". */
    public String history(String ref) {
        String[] tokens = ref.trim().split("\\s+");
        String tc = tokens[0];
        Map<String, String> f = new LinkedHashMap<>();
        for (int i = 1; i < tokens.length; i++) {
            int eq = tokens[i].indexOf('=');
            if (eq > 0) {
                f.put(tokens[i].substring(0, eq).toLowerCase(Locale.ROOT), tokens[i].substring(eq + 1));
            }
        }
        String[] p = Index.splitRef(tc);
        if (p == null) {
            return "!! runs:<Folder>/<Testcase> [limit=N] [before=<id>] [env=X] [country=X] [status=X]";
        }
        int limit = Math.max(1, Math.min(200, parseInt(f.get("limit"), 12)));
        StringBuilder where = new StringBuilder(" WHERE Test=? AND TestCase=?");
        List<Object> params = new ArrayList<>(List.of(p[0], p[1]));
        for (String[] k : new String[][]{{"env", "Environment"}, {"country", "Country"}, {"status", "ControlStatus"}}) {
            if (f.containsKey(k[0])) {
                where.append(" AND ").append(k[1]).append("=?");
                params.add(f.get(k[0]));
            }
        }
        return ctx.db.read(c -> {
            Row count = Db.one(c, "SELECT COUNT(*) n FROM testcaseexecution" + where, params.toArray());
            List<Object> pageParams = new ArrayList<>(params);
            String before = "";
            if (f.containsKey("before")) {
                before = " AND ID<?";
                pageParams.add(parseInt(f.get("before"), Integer.MAX_VALUE));
            }
            List<Row> rows = Db.query(c, "SELECT ID, Environment, Country, ControlStatus, ControlMessage, Start, Tag, TestCaseVersion FROM testcaseexecution"
                    + where + before + " ORDER BY ID DESC LIMIT " + (limit + 1), pageParams.toArray());
            if (rows.isEmpty()) {
                return tc + (f.isEmpty() ? " has never been executed" : " has no execution matching " + f);
            }
            boolean moreOlder = rows.size() > limit;
            if (moreOlder) {
                rows = rows.subList(0, limit);
            }
            Map<String, String> filters = new LinkedHashMap<>(f);
            filters.remove("limit");
            filters.remove("before");
            StringBuilder sb = new StringBuilder(tc).append(" — ").append(count == null ? "?" : count.s("n")).append(" executions")
                    .append(filters.isEmpty() ? "" : " matching " + filters).append(", ").append(rows.size()).append(" shown, latest first")
                    .append(f.containsKey("before") ? " before #" + f.get("before") : "").append('\n');
            for (Row r : rows) {
                sb.append(String.format("%-3s", r.s("ControlStatus"))).append(" #").append(r.s("ID")).append(' ')
                        .append(r.s("Environment")).append('/').append(r.s("Country")).append(' ').append(time(r.s("Start")))
                        .append(r.s("TestCaseVersion").isEmpty() ? "" : " v" + r.s("TestCaseVersion")).append(" · ").append(r.s("Tag"))
                        .append("  ").append(Text.truncate(clean(r.s("ControlMessage")), 90)).append('\n');
            }
            if (moreOlder) {
                sb.append("… older: read \"runs:").append(tc).append(f.entrySet().stream().filter(x -> !x.getKey().equals("before"))
                        .map(x -> " " + x.getKey() + "=" + x.getValue()).collect(Collectors.joining()))
                        .append(" before=").append(rows.get(rows.size() - 1).s("ID")).append("\"\n");
            }
            return sb.toString();
        });
    }

    // ---------------------------------------------------------------- details

    private record Details(List<Row> steps, Map<String, List<Row>> actions, Map<String, List<Row>> controls, List<Row> data, List<Row> files,
                           Map<String, List<Row>> byLevel) {
        List<Row> files(String level) {
            return byLevel.getOrDefault(level, List.of());
        }

        boolean hasBadLine() {
            return actions.values().stream().flatMap(List::stream).anyMatch(a -> isBad(a.s("ReturnCode")))
                    || controls.values().stream().flatMap(List::stream).anyMatch(ct -> isBad(ct.s("ReturnCode")));
        }
    }

    private Details details(Connection c, long id) throws SQLException {
        List<Row> steps = Db.query(c, "SELECT Step, `index`, Sort, ReturnCode, ReturnMessage, Description FROM testcasestepexecution"
                + " WHERE ID=? ORDER BY Start, Sort, `index`", id);
        Map<String, List<Row>> actions = new LinkedHashMap<>();
        for (Row a : Db.query(c, "SELECT * FROM testcasestepactionexecution WHERE ID=? ORDER BY Step, `index`, Sort, Sequence", id)) {
            actions.computeIfAbsent(a.s("Step") + "/" + a.s("index"), k -> new ArrayList<>()).add(a);
        }
        Map<String, List<Row>> controls = new LinkedHashMap<>();
        for (Row ct : Db.query(c, "SELECT * FROM testcasestepactioncontrolexecution WHERE ID=? ORDER BY Step, `index`, Sequence, Sort, ControlSequence", id)) {
            controls.computeIfAbsent(ct.s("Step") + "/" + ct.s("index") + "/" + ct.s("Sequence"), k -> new ArrayList<>()).add(ct);
        }
        List<Row> data = Db.query(c, "SELECT Property, `Index`, Value, RC, RMessage FROM testcaseexecutiondata WHERE ID=? ORDER BY Property, `Index`", id);
        List<Row> files = Db.query(c, "SELECT ID, Level, FileDesc, Filename, FileType FROM testcaseexecutionfile WHERE ExeID=? ORDER BY ID", id);
        Map<String, List<Row>> byLevel = new LinkedHashMap<>();
        for (Row f : files) {
            if (!f.s("Level").isEmpty()) {
                byLevel.computeIfAbsent(f.s("Level"), k -> new ArrayList<>()).add(f);
            }
        }
        return new Details(steps, actions, controls, data, files, byLevel);
    }

    /** The level Cerberus files a line's screenshots, page sources and service calls under. */
    private static String level(Row exe, Row action, Row control) {
        return exe.s("Test") + "-" + exe.s("TestCase") + "-" + action.s("Step") + "-" + action.s("index") + "-" + action.s("Sequence")
                + (control != null ? "-" + control.s("ControlSequence") : "");
    }

    private static boolean hasBad(Details d, String stepKey) {
        return !worst(d, stepKey).equals("OK");
    }

    /** The worst return code among a step's actions and controls. */
    private static String worst(Details d, String stepKey) {
        String worst = "OK";
        for (Row a : d.actions.getOrDefault(stepKey, List.of())) {
            if (isBad(a.s("ReturnCode"))) {
                worst = a.s("ReturnCode");
            }
            for (Row ct : d.controls.getOrDefault(stepKey + "/" + a.s("Sequence"), List.of())) {
                if (isBad(ct.s("ReturnCode"))) {
                    worst = ct.s("ReturnCode");
                }
            }
        }
        return worst;
    }

    private static String line(Row r, String nameColumn) {
        return line(r, nameColumn, false);
    }

    private static String line(Row r, String nameColumn, boolean full) {
        StringBuilder sb = new StringBuilder(r.s(nameColumn));
        List<String> values = new ArrayList<>(List.of(r.s("Value1"), r.s("Value2"), r.s("Value3")));
        while (!values.isEmpty() && values.get(values.size() - 1).isEmpty()) {
            values.remove(values.size() - 1);
        }
        for (String v : values) {
            sb.append(' ').append(Text.quote(full ? v : Text.truncate(v, 80)));
        }
        return sb.toString();
    }

    private static void message(StringBuilder sb, String message, boolean bad, boolean full) {
        String m = clean(message);
        if (!m.isEmpty()) {
            sb.append(" — ").append(full ? m : Text.truncate(m, bad ? 220 : 90));
        }
    }

    /** The engine's message on one line, without the placeholders it sometimes leaves in. */
    static String clean(String message) {
        return NOISE.matcher(Text.oneLine(message)).replaceAll(" ").trim();
    }

    private void hints(StringBuilder sb, Details d, Row exe, Row action, Row control, String indent) {
        Row failing = control != null ? control : action;
        String message = failing.s("ReturnMessage").toLowerCase(Locale.ROOT);
        String why = cause(failing.s("ReturnMessage"));
        if (why != null) {
            sb.append(indent).append("↳ ").append(why).append('\n');
        }
        String difference = difference(failing, control != null);
        if (difference != null) {
            sb.append(indent).append("↳ ").append(difference).append('\n');
        }
        String selector = failing.s("Value1");
        if (selector.isBlank() || !selector.contains("=")) {
            return;
        }
        String html = pageSource(d, exe, action, control);
        if (html == null) {
            return;
        }
        boolean notFound = NOT_FOUND.stream().anyMatch(message::contains);
        // The selector itself, evaluated on the saved page, before any look-alike.
        String diagnosis = PageHints.diagnose(selector, html, notFound);
        if (diagnosis != null && !diagnosis.isEmpty()) {
            sb.append(indent).append("↳ ").append(diagnosis).append(" (read page:").append(exe.s("ID")).append(")\n");
        } else if (notFound && PageHints.typography(selector, html) != null) {
            sb.append(indent).append("↳ ").append(PageHints.typography(selector, html)).append(" (read page:").append(exe.s("ID")).append(")\n");
        } else if (notFound) {
            List<PageHints.Hint> hints = PageHints.forSelector(selector, html, 3);
            if (hints.isEmpty()) {
                sb.append(indent).append("↳ nothing in the saved page resembles ").append(selector).append('\n');
            } else {
                sb.append(indent).append("↳ ").append(selector).append(" is not in the saved page (read page:").append(exe.s("ID")).append("); closest: ")
                        .append(hints.stream().map(h -> h.element() + (h.selector() == null ? "" : " (" + h.selector() + ")"))
                                .collect(Collectors.joining(" | "))).append('\n');
            }
        }
        // What the element reads, only where a text was compared.
        if (control != null && !notFound && control.s("Control").matches("(?i).*(text|string|value|number|attribute|title|url).*")) {
            String text = PageHints.textOf(selector, html);
            if (text != null && !text.isEmpty()) {
                sb.append(indent).append("↳ in the saved page, ").append(selector).append(" reads ").append(Text.quote(text)).append('\n');
            }
        }
    }

    /**
     * What a failure says about the world rather than the testcase: an address that does not resolve, a site that does
     * not answer, a robot that could not start, an element covered or stale. Null when the message says none of these.
     */
    static String cause(String message) {
        String m = Text.nz(message).toLowerCase(Locale.ROOT);
        if (m.isEmpty()) {
            return null;
        }
        if (m.contains("err_name_not_resolved") || m.contains("unknownhost") || m.contains("name or service not known")
                || m.contains("nodename nor servname")) {
            return "the address does not resolve (DNS): the environment's URL or the robot's network is wrong, not the testcase (read targets)";
        }
        if (m.contains("err_connection_refused") || m.contains("connection refused")) {
            return "nothing answers at this address (connection refused): is the application up on this environment? (read targets)";
        }
        if (m.contains("err_connection_timed_out") || m.contains("connect timed out") || m.contains("err_timed_out")) {
            return "the site did not answer in time: the application is slow or not reachable from the robot";
        }
        if (m.contains("err_cert") || m.contains("pkix") || m.contains("certificate") && m.contains("ssl")) {
            return "a certificate problem between the robot and the site, not the testcase";
        }
        if (m.contains("could not start robot") || m.contains("could not start a new session") || m.contains("session not created")
                || m.contains("sessionnotcreated") || m.contains("generic selenium server error")) {
            return "the robot could not run a browser: a robot or grid problem, not the testcase (read targets for the robots)";
        }
        if (m.contains("would receive the click") || m.contains("click intercepted")) {
            return "another element covered it when it was clicked (a banner, a modal, an overlay): close that first, or waitVanish it";
        }
        if (m.contains("stale element")) {
            return "the page changed under the robot (a re-render or a navigation): wait for it to settle (waitAfter) before this line";
        }
        if (m.contains("not interactable")) {
            return "the element is there but cannot be used (hidden, disabled, off-screen): scrollTo it or wait until it is visible";
        }
        return null;
    }

    /** Where two long compared values first differ: in a JSON or a sentence, the place to look. */
    private static String difference(Row failing, boolean control) {
        if (!control) {
            return null;
        }
        String name = failing.s("Control");
        String a;
        String b;
        if (name.equals("verifyStringEqual")) {
            a = failing.s("Value1");
            b = failing.s("Value2");
        } else if (name.startsWith("verifyElementTextEqual")) {
            Matcher m = NOT_EQUAL.matcher(Text.nz(failing.s("ReturnMessage")));
            if (!m.find()) {
                return null;
            }
            a = m.group(1);
            b = m.group(2);
        } else {
            return null;
        }
        if (a.length() + b.length() < 60 || a.equals(b)) {
            return null;
        }
        int i = 0;
        while (i < a.length() && i < b.length() && a.charAt(i) == b.charAt(i)) {
            i++;
        }
        if (a.equalsIgnoreCase(b)) {
            return "the values differ only by letter case";
        }
        int from = Math.max(0, i - 20);
        return "the values differ from character " + (i + 1) + " (lengths " + a.length() + " and " + b.length() + "): "
                + Text.quote((from > 0 ? "…" : "") + Text.truncate(a.substring(from), 60)) + " vs "
                + Text.quote((from > 0 ? "…" : "") + Text.truncate(b.substring(Math.min(from, b.length())), 60));
    }

    private String pageSource(Details d, Row exe, Row action, Row control) {
        String level = level(exe, action, control);
        Row best = null;
        for (Row f : d.files) {
            if (!f.s("FileDesc").toLowerCase(Locale.ROOT).contains("page source")) {
                continue;
            }
            if (f.s("Level").equals(level)) {
                best = f;
                break;
            }
            if (best == null || f.s("Level").startsWith(level)) {
                best = f;
            }
        }
        if (best == null) {
            return null;
        }
        try {
            Path p = Path.of(ctx.config.mediaDir, best.s("Filename"));
            if (!Files.exists(p) || Files.size(p) > 5_000_000) {
                return null;
            }
            return Files.readString(p, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return null;
        }
    }

    static boolean isBad(String rc) {
        return List.of("FA", "KO", "NA", "CA").contains(rc);
    }

    private static int parseInt(String v, int def) {
        try {
            return v == null ? def : Integer.parseInt(v.trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    /** Start and End are timestamps in this schema ("2026-10-01 20:39:26.345"); older ones were epoch ms. */
    private static String time(String value) {
        if (value == null || value.isBlank()) {
            return "";
        }
        if (value.matches("\\d{12,}")) {
            return TIME.format(Instant.ofEpochMilli(Long.parseLong(value)));
        }
        return value.length() >= 19 ? value.substring(5, 19) : value;
    }

    private static String duration(Row e) {
        long ms = e.l("DurationMs");
        if (ms <= 0) {
            Long start = epoch(e.s("Start"));
            Long end = epoch(e.s("End"));
            if (start == null || end == null || end < start) {
                return "PE".equals(e.s("ControlStatus")) ? "running" : "?";
            }
            ms = end - start;
        }
        return String.format(Locale.ROOT, "%.1fs", ms / 1000.0);
    }

    private static Long epoch(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.matches("\\d{12,}")) {
            return Long.parseLong(value);
        }
        try {
            return java.sql.Timestamp.valueOf(value.length() > 23 ? value.substring(0, 23) : value).getTime();
        } catch (IllegalArgumentException ex) {
            return null;
        }
    }
}
