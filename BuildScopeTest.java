import java.nio.file.*;
import java.util.*;

public class BuildScopeTest {
    static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    static void invalid(String... lines) {
        try {
            new BuildScope(List.of(lines));
            throw new AssertionError("Invalid graph accepted");
        } catch (IllegalArgumentException expected) { }
    }

    static void git(Path root, String... args) throws Exception {
        var cmd = new ArrayList<>(List.of("git","-c","user.name=Test","-c","user.email=test@example.invalid"));
        cmd.addAll(List.of(args));
        check(new ProcessBuilder(cmd).directory(root.toFile()).inheritIO().start().waitFor() == 0);
    }

    static void renameTest() throws Exception {
        Path root = Files.createTempDirectory("buildscope-test");
        try {
            git(root,"init","-q");
            Files.createDirectories(root.resolve("a"));
            Files.createDirectories(root.resolve("b"));
            Files.writeString(root.resolve("a/with space.txt"),"demo");
            git(root,"add",".");
            git(root,"commit","-qm","start");
            Files.move(root.resolve("a/with space.txt"),root.resolve("b/with space.txt"));
            git(root,"add","-A");
            git(root,"commit","-qm","move");
            check(BuildScope.diff(root,"HEAD~1").equals(List.of("a/with space.txt","b/with space.txt")));
            check(BuildScope.diff(root,"HEAD").isEmpty());
        } finally {
            // This directory was allocated by this test and contains only its fixture.
            try (var paths=Files.walk(root)) {
                for (Path p : paths.sorted(Comparator.reverseOrder()).toList()) {
                    if (!Files.isWritable(p)) p.toFile().setWritable(true);
                    Files.delete(p);
                }
            }
        }
    }

    static void randomized() {
        var rng = new Random(12);
        for (int t=0;t<500;t++) {
            var lines = new ArrayList<String>();
            var times = new int[24];
            var edges = new boolean[24][24];
            for (int i=0;i<24;i++) {
                times[i]=1+rng.nextInt(30);
                String row="m"+i+" src/"+i+" "+times[i];
                for (int j=0;j<i;j++) if (rng.nextDouble()<0.15) {
                    edges[i][j]=true;
                    row+=" m"+j;
                }
                lines.add(row);
            }
            int seed=rng.nextInt(24);
            Collections.shuffle(lines,rng);
            var result=new BuildScope(lines).plan(List.of("src/"+seed+"/code.java"));
            // Independent reference: fixed-point propagation, then longest times in ID order.
            boolean[] active = new boolean[24];
            active[seed]=true;
            for (int pass=0;pass<24;pass++)
                for (int i=23;i>=0;i--) for (int j=0;j<i;j++)
                    active[i] |= edges[i][j] && active[j];
            var expected=new TreeMap<String,Long>();
            long[] end=new long[24];
            for (int i=0;i<24;i++) if (active[i]) {
                long start=0;
                for (int j=0;j<i;j++) if (edges[i][j]) start=Math.max(start,end[j]);
                end[i]=start+times[i];
                expected.put("m"+i,end[i]);
            }
            check(result.duration()==Collections.max(expected.values()));
            for (var job : result.jobs()) check(expected.remove(job.module().name())==job.end());
            check(expected.isEmpty());
        }
    }

    public static void main(String[] args) throws Exception {
        invalid("a a 1 b","b b 1 a");
        invalid("a a 1 missing");
        invalid("x a 3","x b 3");
        invalid("x a 3","y a 2");
        invalid("x a 0");
        var graph=new BuildScope(List.of("root lib 2","leaf lib/tools 4","api svc 7 root leaf"));
        check(graph.owner("liberty/x")==null);
        check(graph.owner("lib/tools/x").equals("leaf"));
        var all=graph.plan(List.of("build.gradle"));
        check(!all.fallback().isEmpty() && all.jobs().size()==3);
        check(all.duration()==11 && all.workerSeconds()==13);
        check(all.chain().equals(List.of("leaf","api")));
        check(!BuildScope.report(all,"<script>").contains("<script>"));
        check(graph.plan(List.of("lib/a","lib/tools/b")).jobs().size()==3);
        check(graph.plan(List.of()).jobs().isEmpty());
        randomized();
        renameTest();
        System.out.println("Graph checks, 500 randomized DAGs and Git rename passed");
    }
}
