package edu.swu.fcj.spanrpc.codec;

import edu.swu.fcj.spanrpc.model.MethodCatalog;
import edu.swu.fcj.spanrpc.model.TypeShape;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import javax.tools.ToolProvider;
import java.lang.module.ModuleFinder;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

import static edu.swu.fcj.spanrpc.codec.PlanPreparerTest.*;
import static org.junit.jupiter.api.Assertions.*;

public class PreparationBoundaryTest {
    @TempDir Path temp;

    private Path compile(String label, Map<String, String> sources, Path... dependencies) throws Exception {
        Path sourceDir = Files.createDirectories(temp.resolve(label + "-src"));
        Path output = Files.createDirectories(temp.resolve(label + "-classes"));
        var arguments = new ArrayList<>(List.of("--release", "21", "-encoding", "UTF-8", "-d", output.toString()));
        if (dependencies.length != 0) {
            arguments.add("-classpath");
            arguments.add(String.join(java.io.File.pathSeparator, Arrays.stream(dependencies).map(Path::toString).toList()));
        }
        for (var source : sources.entrySet()) {
            Path path = sourceDir.resolve(source.getKey());
            Files.createDirectories(path.getParent());
            Files.writeString(path, source.getValue());
            arguments.add(path.toString());
        }
        assertEquals(0, ToolProvider.getSystemJavaCompiler().run(null, null, null, arguments.toArray(String[]::new)));
        return output;
    }

    private URLClassLoader loader(Path... paths) throws Exception {
        var urls = new URL[paths.length];
        for (int i = 0; i < paths.length; i++) urls[i] = paths[i].toUri().toURL();
        return new URLClassLoader(urls, ClassLoader.getPlatformClassLoader());
    }

    private String wideBean(String name, int properties) {
        var source = new StringBuilder("package fixture; public class " + name + " {");
        for (int i = 0; i < properties; i++) {
            source.append("public String getP").append(i).append("(){return null;}")
                    .append("public void setP").append(i).append("(String value){}");
        }
        return source.append('}').toString();
    }

    @Test
    void real256PropertiesAreAcceptedAnd257RejectedBeforeSlotAllocation() throws Exception {
        Path output = compile("wide", Map.of(
                "fixture/Exact.java", wideBean("Exact", 256),
                "fixture/Over.java", wideBean("Over", 257),
                "fixture/ExactApi.java", "package fixture; public interface ExactApi { Exact value(); }",
                "fixture/OverApi.java", "package fixture; public interface OverApi { Over value(); }"));
        try (var loader = loader(output)) {
            var catalog = MethodCatalog.inspect(loader.loadClass("fixture.ExactApi"));
            var budget = new PrepareBudget(PrepareLimits.defaults());
            var entries = new PlanPreparer().prepare(catalog, budget, StructureLimits.defaults());
            var plan = ready(entries, catalog, "value");
            assertEquals(256, plan.beans().find(plan.result()).properties().size());
            assertEquals("p0", plan.beans().find(plan.result()).properties().getFirst().name());
            assertEquals("Preparation property limit exceeded",
                    failure(loader.loadClass("fixture.OverApi"), PrepareLimits.defaults()).getMessage());
            System.out.println("SER-01 256 properties work=" + (65_536 - budget.remainingWork()));
        }
    }

    private Map<String, String> shapeGraph() {
        var source = new StringBuilder("package fixture; import java.util.*; public class Graph {");
        for (int i = 0; i < 11; i++) {
            String child = "N" + (i + 1);
            source.append("public static class N").append(i).append("<T>{")
                    .append("public ").append(child).append("<List<T>> getLeft(){return null;}")
                    .append("public void setLeft(").append(child).append("<List<T>> v){}")
                    .append("public ").append(child).append("<Set<T>> getRight(){return null;}")
                    .append("public void setRight(").append(child).append("<Set<T>> v){}}");
        }
        source.append("public static class N11<T>{public String getValue(){return null;} public void setValue(String v){}}}");
        return Map.of("fixture/Graph.java", source.toString(),
                "fixture/Api.java", "package fixture; public interface Api { Graph.N0<String> value(); }");
    }

    @Test
    void real4096DistinctShapesAreCountedAcrossAFullGenericBeanClosure() throws Exception {
        Path output = compile("shapes", shapeGraph());
        try (var loader = loader(output)) {
            Class<?> api = loader.loadClass("fixture.Api");
            var catalog = MethodCatalog.inspect(api);
            // 4095 distinct bean shapes in 12 levels, plus one shared String leaf.
            long work = 100_000_000;
            var budget = new PrepareBudget(new PrepareLimits(64, 4096, 256, work));
            var plan = ready(new PlanPreparer().prepare(catalog, budget, StructureLimits.defaults()), catalog, "value");
            assertNotNull(plan.beans().find(plan.result()));
            assertEquals("Preparation shape count limit exceeded",
                    failure(api, new PrepareLimits(64, 4095, 256, work)).getMessage());
            assertEquals("Preparation work limit exceeded", failure(api, PrepareLimits.defaults()).getMessage());
            System.out.println("SER-01 4096 shapes work=" + (work - budget.remainingWork()));
        }
    }

    public interface FailedAttempt { Object aBad(); String zGood(); }
    public interface Deep { List<List<List<String>>> value(); }
    interface Collision<Aa, BB> {}

    @Test
    void failedAttemptsCountAndDepthAndHashCollisionsAreMetered() {
        assertEquals("Preparation shape count limit exceeded",
                failure(FailedAttempt.class, new PrepareLimits(64, 1, 256, 65_536)).getMessage());
        var catalog = MethodCatalog.inspect(FailedAttempt.class);
        assertEquals(2, new PlanPreparer().prepare(catalog, new PrepareLimits(64, 2, 256, 65_536),
                StructureLimits.defaults()).size());
        var deep = MethodCatalog.inspect(Deep.class);
        assertEquals(1, new PlanPreparer().prepare(deep, new PrepareLimits(4, 4096, 256, 65_536),
                StructureLimits.defaults()).size());
        assertEquals("Preparation depth limit exceeded",
                failure(Deep.class, new PrepareLimits(3, 4096, 256, 65_536)).getMessage());

        var variables = Collision.class.getTypeParameters();
        var left = new TypeShape.Variable(variables[0]);
        var right = new TypeShape.Variable(variables[1]);
        assertNotEquals(left, right);
        assertEquals(left.hashCode(), right.hashCode());
        var budget = new PrepareBudget(new PrepareLimits(64, 10, 10, 100));
        var table = new ShapeTable<String>(budget);
        table.add(left, "left");
        assertNull(table.get(right));
        table.add(right, "right");
        long before = budget.remainingWork();
        assertEquals("right", table.get(right));
        assertEquals(5, before - budget.remainingWork()); // hash + both operands for each of two comparisons
        assertEquals("left", table.get(left));
    }

    @Test
    void actualClassLoaderIdentityAndVisibleAnnotationConflictsArePreserved() throws Exception {
        Path annotations = compile("annotation", Map.of(
                "com/fasterxml/jackson/annotation/JsonIgnore.java",
                "package com.fasterxml.jackson.annotation; import java.lang.annotation.*; @Retention(RetentionPolicy.RUNTIME) public @interface JsonIgnore {}",
                "com/fasterxml/jackson/annotation/JacksonAnnotationsInside.java",
                "package com.fasterxml.jackson.annotation; import java.lang.annotation.*; @Retention(RetentionPolicy.RUNTIME) public @interface JacksonAnnotationsInside {}"));
        Path output = compile("annotated", Map.of(
                "fixture/Api.java", """
                    package fixture;
                    public interface Api { Bean bean(); Marked marked(); String ok(); }
                    """,
                "fixture/Bean.java", """
                    package fixture;
                    public class Bean {
                        @com.fasterxml.jackson.annotation.JsonIgnore public String getSecret(){return "";}
                        public void setSecret(String value){}
                    }
                    """,
                "fixture/Marked.java", """
                    package fixture;
                    @Mark public class Marked {
                        public String getValue(){return "";}
                        public void setValue(String value){}
                    }
                    """,
                "fixture/Mark.java", """
                    package fixture;
                    @java.lang.annotation.Retention(java.lang.annotation.RetentionPolicy.RUNTIME)
                    @com.fasterxml.jackson.annotation.JacksonAnnotationsInside public @interface Mark {}
                    """), annotations);
        try (var visible = loader(output, annotations); var absent = loader(output); var other = loader(output)) {
            var first = MethodCatalog.inspect(visible.loadClass("fixture.Api"));
            var second = MethodCatalog.inspect(absent.loadClass("fixture.Api"));
            var third = MethodCatalog.inspect(other.loadClass("fixture.Api"));
            var known = prepare(first);
            for (String name : List.of("bean", "marked")) {
                assertEquals(PlanReason.ANNOTATION, assertInstanceOf(PlanEntry.Unsupported.class, known.get(method(first, name))).reason());
            }
            var local = prepare(second);
            var plan = ready(local, second, "bean");
            var foreign = ready(prepare(third), third, "bean");
            assertEquals(method(second, "bean").signature(), method(third, "bean").signature());
            assertNotEquals(plan.result(), foreign.result());
            assertNull(plan.beans().find(foreign.result()));
            assertNull(local.get(method(third, "bean")));
            assertTrue(second.resolveLocal(third.serviceInterface().getMethod("bean")).isEmpty());
        }
    }

    @Test
    void publicLookupRespectsActualNamedModuleExports() throws Exception {
        Path output = compile("module", Map.of(
                "module-info.java", "module fixture.module { exports fixture.api; exports fixture.open; exports fixture.qualified to java.base; }",
                "fixture/api/Api.java", "package fixture.api; public interface Api { fixture.open.Bean open(); fixture.qualified.Bean qualified(); fixture.hidden.Bean hidden(); }",
                "fixture/open/Bean.java", "package fixture.open; public class Bean { public String getValue(){return null;} public void setValue(String v){} }",
                "fixture/qualified/Bean.java", "package fixture.qualified; public class Bean { public String getValue(){return null;} public void setValue(String v){} }",
                "fixture/hidden/Bean.java", "package fixture.hidden; public class Bean { public String getValue(){return null;} public void setValue(String v){} }"));
        ModuleFinder finder = ModuleFinder.of(output);
        var configuration = ModuleLayer.boot().configuration().resolve(finder, ModuleFinder.of(), Set.of("fixture.module"));
        var layer = ModuleLayer.boot().defineModulesWithOneLoader(configuration, ClassLoader.getPlatformClassLoader());
        Class<?> api = layer.findLoader("fixture.module").loadClass("fixture.api.Api");
        assertTrue(api.getModule().isNamed());
        var catalog = MethodCatalog.inspect(api);
        var entries = prepare(catalog);
        assertNotNull(ready(entries, catalog, "open").beans());
        for (String name : List.of("qualified", "hidden")) {
            assertEquals(PlanReason.ACCESS, assertInstanceOf(PlanEntry.Unsupported.class, entries.get(method(catalog, name))).reason());
        }
    }

    @Test
    void actualMissingReflectionDependencyAbortsWholePreparationAndNextCatalogWorks() throws Exception {
        Path dependency = compile("dependency", Map.of("fixture/Missing.java", "package fixture; public class Missing {}"));
        Path output = compile("broken", Map.of(
                "fixture/Api.java", "package fixture; public interface Api { String aGood(); Bean zBroken(); }",
                "fixture/Bean.java", "package fixture; public class Bean { public Missing getValue(){return null;} public void setValue(Missing v){} }"),
                dependency);
        try (var loader = loader(output)) {
            var broken = MethodCatalog.inspect(loader.loadClass("fixture.Api"));
            var failure = assertThrows(PlanFailure.class, () -> prepare(broken));
            assertEquals(PlanFailure.Reason.INTERNAL, failure.reason());
            assertEquals("Cannot prepare trusted method metadata", failure.getMessage());
        }
        assertEquals(1, prepare(MethodCatalog.inspect(Deep.class)).size());
    }
}
