package com.translator.provider;

import com.translator.ContentHash;
import com.translator.provider.ProviderPolicy.Route;
import com.translator.provider.ProviderPolicy.Task;
import com.translator.state.security.RequestSecurityContext;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;

/** A single deadline covers policy resolution, provider calls and explicit fallback.
 * @author navneet.prabhakar
 */
@Service
public record ProviderGateway(ProviderPolicy policy, Transport transport) {
    public record Reply(ChatResponse chat, float[] vector, int tokens) {}
    public record Answer(String text, Route route) {}
    public interface Transport {
        Reply call(Route route, Prompt prompt, String embeddingInput, Duration timeout);
    }
    @org.springframework.web.bind.annotation.ResponseStatus(org.springframework.http.HttpStatus.SERVICE_UNAVAILABLE)
    public static final class Unavailable extends RuntimeException {
        public Unavailable() { super("Model unavailable"); }
    }

    public static long deadline() { return System.nanoTime()+TimeUnit.SECONDS.toNanos(60); }
    public Route embeddingRoute(RequestSecurityContext ctx) { return policy.resolve(ctx,Task.EMBEDDING,"EMBEDDING"); }

    public Answer chat(RequestSecurityContext ctx, Task task, String version, String system, String input, long deadline) {
        return chat(ctx,task,version,system,input,deadline,() -> {});
    }

    public Answer chat(RequestSecurityContext ctx, Task task, String version, String system, String input,
                       long deadline, Runnable beforeAttempt) {
        if (task!=Task.INTENT && task!=Task.DESCRIPTION) throw ProviderPolicy.denied();
        var route = policy.resolve(ctx,task,task.name());
        long end = Math.min(deadline, System.nanoTime()+TimeUnit.SECONDS.toNanos(route.seconds()));
        var prompt = new Prompt(List.of(new SystemMessage(system),new UserMessage(input)));
        Route alternate = null;
        if (route.fallback()!=null) {
            String[] parts = route.fallback().split("@",-1);
            if (parts.length!=2 || parts[0].equals(route.id())) throw ProviderPolicy.denied();
            alternate = policy.resolve(ctx,task,parts[0]);
            if (!alternate.toString().equals(route.fallback()) || alternate.fallback()!=null) throw ProviderPolicy.denied();
        }
        for (var current : alternate==null ? List.of(route) : List.of(route,alternate)) {
            if (current!=route) requireCurrent(ctx,task,route);
            beforeAttempt.run();
            try {
                var reply = invoke(ctx,task,current,prompt,null,version,end);
                return new Answer(reply.chat().getResult().getOutput().getText(),current);
            } catch (Unavailable failure) {
                if (current!=route || alternate==null || Thread.currentThread().isInterrupted()) throw failure;
            }
        }
        throw new Unavailable();
    }

    public float[] embed(RequestSecurityContext ctx, Route route, String text, long deadline) {
        return invoke(ctx,Task.EMBEDDING,route,null,text,"embedding-v1",deadline).vector();
    }

    private static void normalize(Route route,float[] vector) {
        if (vector==null || vector.length!=route.dimensions()) throw new Unavailable();
        double norm=0;
        for (float v : vector) norm+=(double)v*v;
        if (!Double.isFinite(norm) || norm==0) throw new Unavailable();
        double scale=Math.sqrt(norm);
        for (int i=0;i<vector.length;i++) vector[i]/=scale;
    }

    public ChatResponse analytics(RequestSecurityContext ctx, Route route, Prompt prompt) {
        return invoke(ctx,Task.ANALYTICS,route,prompt,null,"analytics-v1",deadline()).chat();
    }

    private void requireCurrent(RequestSecurityContext ctx, Task task, Route expected) {
        if (!expected.equals(policy.resolve(ctx,task,expected.id()))) throw ProviderPolicy.denied();
    }

    private Reply invoke(RequestSecurityContext ctx, Task task, Route route, Prompt prompt, String embedding,
                         String version, long deadline) {
        String text = prompt==null ? embedding : prompt.getContents();
        int bytes = text.getBytes(StandardCharsets.UTF_8).length;
        if (bytes>32768 || bytes==0 || System.nanoTime()>=deadline) throw new Unavailable();
        int estimate = bytes + (prompt==null ? 32 : 2176);
        requireCurrent(ctx,task,route);
        String id = policy.reserve(ctx,estimate);
        long start=System.nanoTime();
        int used=0;
        boolean success=false;
        FutureTask<Reply> future=null;
        try {
            long end=Math.min(deadline,start+TimeUnit.SECONDS.toNanos(route.seconds()));
            long remaining=end-System.nanoTime();
            if (remaining<=0) throw new Unavailable();
            future=new FutureTask<>(() -> transport.call(route,prompt,embedding,Duration.ofNanos(remaining)));
            used=estimate;
            Thread.startVirtualThread(future);
            var reply=future.get(end-System.nanoTime(),TimeUnit.NANOSECONDS);
            if (reply.tokens()>0) used=reply.tokens();
            requireCurrent(ctx,task,route);
            if (System.nanoTime()>=end || prompt!=null && (reply.chat()==null || reply.chat().getResult()==null))
                throw new Unavailable();
            if (task==Task.EMBEDDING) normalize(route,reply.vector());
            success=true;
            return reply;
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new Unavailable();
        } catch (ExecutionException ex) {
            if (ex.getCause() instanceof org.springframework.security.access.AccessDeniedException) throw ProviderPolicy.denied();
            throw new Unavailable();
        } catch (TimeoutException ex) {
            throw new Unavailable();
        } finally {
            if (future!=null) future.cancel(true);
            boolean interrupted=Thread.interrupted();
            try {
                policy.finish(ctx,id,route,task,version,ContentHash.sha256Hex(text),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start),used,success);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }
}
