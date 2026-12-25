import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;

/** Predict which modules need CI work without running any build commands. */
public class BuildScope {
    record Module(String name, String dir, int seconds, List<String> needs) {}
    record Job(Module module, long start, long end, String why, boolean critical) {}
    record Plan(List<Job> jobs, int total, long duration, long workerSeconds,
                String fallback, List<String> chain) {}

    final Map<String, Module> graph = new TreeMap<>();
    final Map<String, String> dirs = new HashMap<>();
    final Map<String, List<String>> consumers = new HashMap<>();
    final List<String> order = new ArrayList<>();

    BuildScope(List<String> lines) {
        for (String raw : lines) {
            String line = raw.strip();
            if (line.isEmpty() || line.startsWith("#")) continue;
            String[] f = line.split("\\s+");
            if (f.length < 3 || !f[0].matches("[A-Za-z0-9_.-]+") ||
                    !f[1].matches("[A-Za-z0-9_.-]+(/[A-Za-z0-9_.-]+)*") ||
                    Arrays.stream(f[1].split("/")).anyMatch(s -> s.equals(".") || s.equals("..")))
                throw new IllegalArgumentException("Invalid module line: " + line);
            int seconds = Integer.parseInt(f[2]);
            if (seconds <= 0 || graph.containsKey(f[0]) || dirs.put(f[1], f[0]) != null)
                throw new IllegalArgumentException("Duplicate name, directory or invalid duration: " + line);
            var needs = List.copyOf(Arrays.asList(f).subList(3, f.length));
            if (new HashSet<>(needs).size() != needs.size())
                throw new IllegalArgumentException("Repeated prerequisite: " + line);
            graph.put(f[0], new Module(f[0], f[1], seconds, needs));
            consumers.put(f[0], new ArrayList<>());
        }
        if (graph.isEmpty()) throw new IllegalArgumentException("Empty manifest");
        var degree = new HashMap<String, Integer>();
        var ready = new ArrayDeque<String>();
        for (Module m : graph.values()) {
            degree.put(m.name, m.needs.size());
            if (m.needs.isEmpty()) ready.add(m.name);
            for (String parent : m.needs) {
                if (!graph.containsKey(parent)) throw new IllegalArgumentException("Unknown module: " + parent);
                consumers.get(parent).add(m.name);
            }
        }
        while (!ready.isEmpty()) {
            String name = ready.remove();
            order.add(name);
            for (String next : consumers.get(name))
                if (degree.merge(next, -1, Integer::sum) == 0) ready.add(next);
        }
        if (order.size() != graph.size()) throw new IllegalArgumentException("Dependency cycle");
    }

    // Look up directory segments, not string prefixes. A nested module wins.
    String owner(String path) {
        if (path.startsWith("/") || Arrays.asList(path.split("/")).contains("..")) return null;
        for (int i = path.lastIndexOf('/'); i > 0; i = path.lastIndexOf('/', i - 1)) {
            String match = dirs.get(path.substring(0,i));
            if (match != null) return match;
        }
        return null;
    }

    Plan plan(List<String> paths) {
        var reasons = new TreeMap<String,String>();
        String fallback = "";
        for (String file : paths) {
            String module = owner(file);
            if (module == null) {
                fallback = "Unmapped path: " + file;
                for (String name : order) reasons.put(name, "full rebuild");
                break;
            }
            reasons.put(module, "changed");
        }
        // Multi-source BFS gives one shortest explanation per selected module.
        var queue = new ArrayDeque<>(reasons.keySet());
        while (!queue.isEmpty()) {
            String name = queue.remove();
            for (String next : consumers.get(name))
                if (reasons.putIfAbsent(next, "via " + name) == null) queue.add(next);
        }

        // Unchanged dependencies are assumed cached. Follow the slowest selected parent.
        var ends = new HashMap<String,Long>();
        var previous = new HashMap<String,String>();
        String last = null;
        long duration = 0, work = 0;
        for (String name : order) {
            if (!reasons.containsKey(name)) continue;
            Module m = graph.get(name);
            long start = 0;
            for (String dep : m.needs) {
                if (ends.getOrDefault(dep,0L) > start) {
                    start = ends.get(dep);
                    previous.put(name, dep);
                }
            }
            long end = start + m.seconds;
            work += m.seconds;
            ends.put(name, end);
            if (end > duration) { last = name; duration = end; }
        }
        var chain = new ArrayDeque<String>();
        while (last != null) { chain.addFirst(last); last = previous.get(last); }
        var critical = new HashSet<>(chain);
        var jobs = new ArrayList<Job>();
        for (String name : order) if (ends.containsKey(name)) {
            Module m = graph.get(name);
            long end = ends.get(name);
            jobs.add(new Job(m, end - m.seconds, end, reasons.get(name), critical.contains(name)));
        }
        jobs.sort(Comparator.comparingLong(Job::start).thenComparing(j -> j.module.name));
        return new Plan(jobs, graph.size(), duration, work, fallback, List.copyOf(chain));
    }

    static List<String> diff(Path repo, String base) throws Exception {
        if (!base.matches("[a-zA-Z0-9_][a-zA-Z0-9_./~^-]*") || base.contains(".."))
            throw new IllegalArgumentException("Use a single commit or ref");
        var process = new ProcessBuilder("git", "diff", "--name-only", "--no-renames",
                "-z", base, "HEAD", "--").directory(repo.toFile())
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        if (process.waitFor() != 0) throw new IOException("Git diff failed");
        return output.isEmpty() ? List.of() : Arrays.asList(output.split("\0"));
    }

    static String escape(String text) {
        return text.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }

    static String report(Plan p, String label) {
        StringBuilder out = new StringBuilder("""
            <!doctype html><html lang="en"><meta charset="utf-8">
            <meta name="viewport" content="width=device-width, initial-scale=1">
            <title>BuildScope | Impact report</title>
            <style>
            *{box-sizing:border-box}body{background:#f6f5ef;color:#1d292b;margin:0 auto;width:min(94%,990px);font:16px/1.55 system-ui}
            header,footer{display:flex;justify-content:space-between;gap:15px;align-items:center;padding:24px 0;border-bottom:1px solid #cad2c9}
            header b{font-size:21px;letter-spacing:-1px}a{color:#106454}h1{font-size:clamp(34px,5.5vw,62px);letter-spacing:-.055em;line-height:1.04;margin:20px 0}
            small,code,summary{font:14px/1.6 monospace}small{display:block;margin-top:36px;color:#246353;letter-spacing:.08em}
            section{padding:20px 26px;background:#142e31;color:#e9fff5;display:flex;gap:5%;margin:26px 0;border-radius:16px}
            strong{display:block;font-size:clamp(22px,4vw,38px);color:#aff5cc}section div{flex:1}
            details{border-top:1px solid #ccd4cb;padding:12px 0}summary{display:grid;grid-template-columns:23% 1fr 15%;align-items:center;cursor:pointer}
            summary:hover,details[open]{background:#e4ebe1}summary b{overflow-wrap:anywhere}summary span{text-align:right}
            .track{height:23px;background:repeating-linear-gradient(90deg,#cad4cc 0 1px,transparent 1px 10%);position:relative}
            i{border-radius:4px;position:absolute;height:100%;background:#7ab7a5;min-width:2px}i.hot{background:#d94f23}
            p,code{overflow-wrap:anywhere}footer{margin-top:28px;flex-wrap:wrap}h2{letter-spacing:-.04em}
            @media(max-width:570px){section{font-size:12px;padding:16px}summary{font-size:12px;grid-template-columns:28% 1fr 15%}header{font-size:13px}}
            </style>
            <header><b>▥ BuildScope</b><a href="https://github.com/rsreehari18/buildscope">Source &amp; CLI ↗</a></header>
            <small>CI PLANNING / IMPACT REPORT</small>
            """);
        out.append("<h1>").append(p.jobs.size()).append(" of ").append(p.total).append(" modules selected</h1><code>")
           .append(escape(label)).append("</code>");
        if (!p.fallback.isEmpty()) out.append("<p>").append(escape(p.fallback)).append("</p>");
        out.append("<section><div><strong>").append(p.duration).append("s</strong>Earliest finish</div><div><strong>")
           .append(p.workerSeconds).append("s</strong>Worker time</div><div><strong>")
           .append(p.total-p.jobs.size()).append("</strong>Skipped modules</div></section>");
        out.append("<h2>Parallel schedule</h2><p>Orange marks one critical path. Select a job for its dependencies and selection reason.</p>");
        for (Job j : p.jobs) {
            Module m = j.module;
            out.append("<details><summary><b>").append(m.name).append("</b><div class=\"track\"><i class=\"")
               .append(j.critical ? "hot" : "").append("\" style=\"left:").append(100.0*j.start/p.duration)
               .append("%;width:").append(100.0*m.seconds/p.duration).append("%\"></i></div><span>")
               .append(m.seconds).append("s</span></summary><code>").append(j.start).append("–").append(j.end)
               .append("s · ").append(j.why).append(" · Requires ").append(m.needs.isEmpty()?"none":String.join(", ",m.needs))
               .append("</code></details>");
        }
        out.append("<p><b>Critical path</b> &nbsp;").append(String.join(" → ",p.chain)).append("</p>");
        return out.append("<footer>Estimated from manifest durations. Assumes unlimited workers and cached unaffected dependencies.</footer></html>").toString();
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 3 || !(args[1].equals("--paths") || (args[1].equals("--since") && args.length == 3)))
            throw new IllegalArgumentException("java BuildScope.java manifest.tsv (--paths file... | --since base)");
        var planner = new BuildScope(Files.readAllLines(Path.of(args[0])));
        boolean git = args[1].equals("--since");
        var paths = git ? diff(Path.of("."),args[2]) : List.of(args).subList(2,args.length);
        var plan = planner.plan(paths);
        String label = git ? args[2] + " → HEAD" : String.join(", ",paths);
        System.out.write((report(plan,label) + "\n").getBytes(StandardCharsets.UTF_8));
        System.out.flush();
    }
}
