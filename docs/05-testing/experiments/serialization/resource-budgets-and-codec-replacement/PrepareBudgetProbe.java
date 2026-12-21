package edu.swu.fcj.spanrpc.experiment.dto;

/** Reuses the actual V2-03 merge and V2-02 accessor scans with one nonrefundable counter. */
public final class PrepareBudgetProbe {
    static final class Work {
        final int max;
        int merge, bean;
        Work(int max) { this.max = max; }
        void charge(boolean binding) {
            if (merge + bean >= max) throw new MethodPlanProbe.Exhausted();
            if (binding) bean++; else merge++;
        }
        int used() { return merge + bean; }
    }
    static MethodPlanProbe.Side prepare(Class<?> api, Work work) throws Exception {
        return MethodPlanProbe.prepare(api,
                new MethodPlanProbe.Budget(65536, () -> work.charge(false)),
                new InheritanceProbe.Budget(64,65536, () -> work.charge(true)), false);
    }
    static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
    static void test(Class<?> api) throws Exception {
        var observed = new Work(65536);
        var result = prepare(api,observed);
        check(observed.merge > 0 && observed.bean > 0, "both stages charged");
        var exact = new Work(observed.used());
        var again = prepare(api,exact);
        check(exact.used() == observed.used() && again.entries().size() == result.entries().size(), "exact");
        var small = new Work(observed.used()-1);
        try { prepare(api,small); throw new AssertionError("partial publication"); }
        catch (MethodPlanProbe.Exhausted expected) {
            check(small.used() == small.max, "one shared budget");
        }
        long unsupported = result.entries().values().stream().filter(MethodPlanProbe.Unavailable.class::isInstance).count();
        check(unsupported > 0, "failed method included");
        System.out.printf("prepare %s merge=%d bean=%d total=%d unsupported=%d exact/one-less passed%n",
                api.getSimpleName(), observed.merge,observed.bean,observed.used(),unsupported);
    }
    public static void main(String[] args) throws Exception {
        test(MethodPlanProbe.Mixed.class);
        test(MethodPlanProbe.WideFirst.class);
    }
}
