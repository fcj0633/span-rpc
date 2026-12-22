package edu.swu.fcj.spanrpc.experiment.review;

import com.fasterxml.jackson.annotation.JsonIgnore;

/** Loaded by two distinct local class loaders, one without the annotation dependency. */
public final class ReviewFixture {
    public interface Service {
        Bean echo(Bean value);
    }
    public static final class Bean {
        private String secret;
        public Bean() {}
        @JsonIgnore public String getSecret() { return secret; }
        public void setSecret(String value) { secret = value; }
    }
    public static class Pair<A,B> {}
    public interface Level0<T> { T expand(T value); }
    public interface Level1<T> extends Level0<Pair<T,T>> {}
    public interface Level2<T> extends Level1<Pair<T,T>> {}
    public interface Level3<T> extends Level2<Pair<T,T>> {}
    public interface Level4<T> extends Level3<Pair<T,T>> {}
    public interface Level5<T> extends Level4<Pair<T,T>> {}
    public interface Level6<T> extends Level5<Pair<T,T>> {}
    public interface Level7<T> extends Level6<Pair<T,T>> {}
    public interface Level8<T> extends Level7<Pair<T,T>> {}
    public interface Level9<T> extends Level8<Pair<T,T>> {}
    public interface Level10<T> extends Level9<Pair<T,T>> {}
    public interface Level11<T> extends Level10<Pair<T,T>> {}
    public interface Level12<T> extends Level11<Pair<T,T>> {}
    public interface Level13<T> extends Level12<Pair<T,T>> {}
    public interface Level14<T> extends Level13<Pair<T,T>> {}
    public interface Level15<T> extends Level14<Pair<T,T>> {}
    public interface Level16<T> extends Level15<Pair<T,T>> {}
    public interface DeepService extends Level16<String> {}
    public interface SmallService extends Level3<String> {}
}
