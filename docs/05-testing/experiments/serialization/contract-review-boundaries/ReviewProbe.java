package edu.swu.fcj.spanrpc.experiment.review;

import com.fasterxml.jackson.core.*;
import edu.swu.fcj.spanrpc.model.*;
import java.io.*;
import java.lang.invoke.MethodHandles;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import static com.fasterxml.jackson.core.JsonToken.*;

/** Small counterexamples for V2-05; no general DTO binder. */
public final class ReviewProbe {
    static void check(boolean condition,String message) {
        if(!condition)throw new AssertionError(message);
    }
    static void loaders()throws Exception {
        var root=Path.of(ReviewProbe.class.getProtectionDomain().getCodeSource().getLocation().toURI()).toUri().toURL();
        // Platform parent can see Java classes, but neither the application nor Jackson annotations.
        try(var isolated=new URLClassLoader(new java.net.URL[]{root},ClassLoader.getPlatformClassLoader())){
            Class<?> first=ReviewFixture.Bean.class;
            Class<?> second=Class.forName(first.getName(),true,isolated);
            check(first.getName().equals(second.getName()) && first!=second,"class identity");
            check(first.getMethod("getSecret").getDeclaredAnnotations().length==1,"annotation visible");
            check(second.getMethod("getSecret").getDeclaredAnnotations().length==0,"absent annotation silently omitted");
            var c1=MethodCatalog.inspect(ReviewFixture.Service.class);
            var c2=MethodCatalog.inspect(Class.forName(ReviewFixture.Service.class.getName(),true,isolated));
            var m1=c1.entries().values().iterator().next();
            var m2=c2.entries().values().iterator().next();
            check(m1.signature().equals(m2.signature()),"same wire key");
            check(!m1.canonicalView().returnType().equals(m2.canonicalView().returnType()),"different class shapes");
            check(c1.resolveLocal(m2.newInvocationMethod()).isEmpty(),"foreign method does not resolve");
            var lookup=MethodHandles.publicLookup();
            var value=lookup.unreflectConstructor(second.getConstructor()).invokeWithArguments();
            lookup.unreflect(second.getMethod("setSecret",String.class)).invokeWithArguments(value,"fixture");
            check(lookup.unreflect(second.getMethod("getSecret")).invokeWithArguments(value).equals("fixture"),"access still possible");
            System.out.println("Q1 same binary names and wire signature, unequal TypeShape, foreign Method rejected");
            System.out.println("Q2 JsonIgnore visible=1, missing annotation dependency=0; accessor still callable");
        }catch(Throwable failure){
            if(failure instanceof Exception e)throw e;
            throw new AssertionError(failure);
        }
    }
    public static class EqualityBean {
        private String value;
        private int hidden;
        public EqualityBean(){}
        EqualityBean(String value,int hidden){this.value=value;this.hidden=hidden;}
        public String getValue(){return value;}
        public void setValue(String value){this.value=value;}
        @Override public boolean equals(Object other){
            return other instanceof EqualityBean b && Objects.equals(value,b.value) && hidden==b.hidden;
        }
        @Override public int hashCode(){return Objects.hash(value,hidden);}
    }
    public static class IdentityBean {
        private String value;
        public IdentityBean(){}
        IdentityBean(String value){this.value=value;}
        public String getValue(){return value;}
        public void setValue(String value){this.value=value;}
    }
    public static class ResourceBean implements AutoCloseable {
        private String value;
        public ResourceBean(){}
        public String getValue(){return value;}
        public void setValue(String value){this.value=value;}
        @Override public void close(){}
    }
    static final JsonFactory JSON=JsonFactory.builder()
            .disable(JsonFactory.Feature.CANONICALIZE_FIELD_NAMES)
            .disable(JsonFactory.Feature.INTERN_FIELD_NAMES)
            .disable(StreamWriteFeature.AUTO_CLOSE_CONTENT).build();
    static String writeEquality(Set<EqualityBean> source)throws IOException{
        var out=new StringWriter();
        var seen=new HashSet<EqualityBean>();
        try(var g=JSON.createGenerator(out)){
            g.writeStartArray();
            for(var item:source){
                String v=item.getValue();
                check(seen.add(item),"source duplicate");
                g.writeStartObject();g.writeStringField("value",v);g.writeEndObject();
            }
            g.writeEndArray();
        }
        return out.toString();
    }
    static int recoverEquality(String wire)throws IOException{
        var result=new LinkedHashSet<EqualityBean>();
        try(var p=JSON.createParser(wire)){
            check(p.nextToken()==START_ARRAY,"root");
            while(p.nextToken()!=END_ARRAY){
                check(p.currentToken()==START_OBJECT && p.nextToken()==FIELD_NAME
                        && p.currentName().equals("value") && p.nextToken()==VALUE_STRING,"property");
                var value=new EqualityBean();value.setValue(p.getText());
                check(p.nextToken()==END_OBJECT,"close");
                if(!result.add(value))throw new IOException("duplicate after recovery");
            }
            check(p.nextToken()==null,"EOF");
        }
        return result.size();
    }
    static int recoverIdentity(String wire)throws IOException{
        var result=new LinkedHashSet<IdentityBean>();
        try(var p=JSON.createParser(wire)){
            check(p.nextToken()==START_ARRAY,"root");
            while(p.nextToken()!=END_ARRAY){
                check(p.currentToken()==START_OBJECT && p.nextToken()==FIELD_NAME
                        && p.currentName().equals("value") && p.nextToken()==VALUE_STRING,"property");
                var value=new IdentityBean();value.setValue(p.getText());
                check(p.nextToken()==END_OBJECT && result.add(value),"distinct recovered identity");
            }
            check(p.nextToken()==null,"EOF");
        }
        return result.size();
    }
    static void equality()throws Exception{
        var source=new LinkedHashSet<>(List.of(new EqualityBean("same",1),new EqualityBean("same",2)));
        check(source.size()==2,"source distinct");
        String wire=writeEquality(source);
        check(wire.equals("[{\"value\":\"same\"},{\"value\":\"same\"}]"),"equal property projection");
        try{recoverEquality(wire);throw new AssertionError("duplicate silently erased");}
        catch(IOException expected){check(expected.getMessage().equals("duplicate after recovery"),"cause");}
        var identity=new LinkedHashSet<>(List.of(new IdentityBean("same"),new IdentityBean("same")));
        check(identity.size()==2 && recoverIdentity(wire)==2,"identity equality differs");
        var resource=ResourceBean.class;
        check(resource.getConstructor()!=null && resource.getMethod("getValue")!=null
                && resource.getMethod("setValue",String.class)!=null && AutoCloseable.class.isAssignableFrom(resource),"shape is not category");
        System.out.println("Q3 unequal source members=2, same transmitted attributes, recovered duplicate rejected; identity members remain 2");
        System.out.println("Q4 AutoCloseable resource has public no-arg and paired accessor: category check needed");
    }
    static void stream()throws Exception{
        byte[] bytes="[1] [2]".getBytes(StandardCharsets.UTF_8);
        var stream=new ByteArrayInputStream(bytes);
        try(var parser=JSON.createParser(new InputStreamReader(stream,StandardCharsets.UTF_8))){
            check(parser.nextToken()==START_ARRAY && parser.nextToken()==VALUE_NUMBER_INT
                    && parser.nextToken()==END_ARRAY,"first root");
            check(stream.available()==0,"prefetch all bytes");
            check(parser.nextToken()==START_ARRAY,"trailing root remains");
        }
        System.out.println("Q5 byte source exhausted at first root; logical next token still START_ARRAY");
    }
    static void diagnostics()throws Exception{
        var factory=JsonFactory.builder().disable(StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION)
                .errorReportConfiguration(ErrorReportConfiguration.builder()
                        .maxErrorTokenLength(64).maxRawContentLength(0).build()).build();
        String input="SENSITIVE_MARKER_"+"x".repeat(1000);
        try(var parser=factory.createParser(new StringReader(input))){
            parser.nextToken();throw new AssertionError("malformed accepted");
        }catch(JsonProcessingException failure){
            check(failure.getOriginalMessage().contains("SENSITIVE_MARKER"),"raw error token can remain");
            check(failure.getOriginalMessage().length()<input.length(),"bounded token");
            System.out.println("Q6 source location disabled/raw length zero, error message can contain input token prefix");
        }
    }
    static long logicalSize(TypeShape value,Set<TypeShape> seen){
        seen.add(value);
        return switch(value){
            case TypeShape.Parameterized p -> {
                long n=1;
                if(p.owner()!=null)n+=logicalSize(p.owner(),seen);
                for(var arg:p.arguments())n+=logicalSize(arg,seen);
                yield n;
            }
            case TypeShape.Array a -> 1+logicalSize(a.component(),seen);
            default -> 1;
        };
    }
    static void directoryBeforeBudget(){
        try {
            MethodCatalog.inspect(ReviewFixture.DeepService.class);
            throw new AssertionError("Q7 oversized directory returned");
        } catch (IllegalArgumentException expected) {
            check(expected.getMessage().equals("Directory work limit exceeded"), "Q7 work rejection");
            System.out.println("Q7 deep directory rejected: "+expected.getMessage());
        }
        var catalog=MethodCatalog.inspect(ReviewFixture.SmallService.class);
        var shape=catalog.entries().values().iterator().next().canonicalView().returnType();
        Set<TypeShape> identity=Collections.newSetFromMap(new IdentityHashMap<>());
        long count=logicalSize(shape,identity);
        check(count==22 && identity.size()==7,"small logical expansion preserved");
        System.out.printf("Q7 small directory built, shape logical occurrences=%d, distinct object identities=%d%n",count,identity.size());
    }
    public static void main(String[] args)throws Exception{
        loaders();equality();stream();diagnostics();directoryBeforeBudget();
    }
}
