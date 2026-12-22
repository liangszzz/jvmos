import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.StreamingChatModel;
import dev.langchain4j.service.AiServices;
import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.TokenStream;
import dev.langchain4j.service.UserMessage;
import dev.langchain4j.service.memory.ChatMemoryAccess;
import dev.langchain4j.store.memory.chat.InMemoryChatMemoryStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * V7f: tool calling through LangChain4j on the in-process runtime. An order-support AI service with two @Tool
 * methods; N concurrent conversations, each asks about one order (needs lookupOrder), half of them then ask for a
 * refund (needs refund with the right id and amount). Checks that the tools were called with the right arguments and
 * that the final answers use the tool results; reports the runtime's prefix/conversation counters.
 *
 *   java -cp ... Lc4jToolsDemo engine=jvmos conversations=24 lifecycle=1 [model=... lib=...]
 */
public class Lc4jToolsDemo {
    record Order(String id, String status, double amount) {}
    static final Map<String, Order> ORDERS = new ConcurrentHashMap<>();
    static final AtomicInteger lookups = new AtomicInteger(), refunds = new AtomicInteger(), badArgs = new AtomicInteger();
    static final Set<String> refunded = ConcurrentHashMap.newKeySet();

    public static class OrderTools {
        @Tool("Look up an order by its id; returns its status and amount")
        public String lookupOrder(@P("the order id, e.g. A-1234") String orderId) {
            lookups.incrementAndGet();
            Order o = ORDERS.get(orderId.strip());
            if (o == null) { badArgs.incrementAndGet(); return "no order " + orderId; }
            return "order " + o.id() + ": status " + o.status() + ", amount " + o.amount() + " USD";
        }
        @Tool("Refund an order; amount in USD must not exceed the order amount")
        public String refund(@P("the order id") String orderId, @P("amount in USD") double amount) {
            refunds.incrementAndGet();
            Order o = ORDERS.get(orderId.strip());
            if (o == null || amount > o.amount() + 1e-6 || amount <= 0) { badArgs.incrementAndGet(); return "refund rejected"; }
            refunded.add(o.id());
            return "refunded " + amount + " USD on order " + o.id();
        }
    }

    interface Support extends ChatMemoryAccess {
        TokenStream chat(@MemoryId String id, @UserMessage String q);
    }

    public static void main(String[] args) throws Exception {
        for (String a : args) { int e = a.indexOf('='); Lc4jBench.A.put(a.substring(0, e), a.substring(e + 1)); }
        int n = Lc4jBench.i("conversations", 24);
        Random r = new Random(3);
        String[] st = {"shipped", "processing", "delivered", "cancelled"};
        for (int k = 0; k < n; k++) { String id = "A-" + (1000 + k * 7); ORDERS.put(id, new Order(id, st[r.nextInt(st.length)], 20 + r.nextInt(400))); }

        StreamingChatModel model = Lc4jBench.model(Lc4jBench.s("engine", "jvmos"));
        var window = new InMemoryChatMemoryStore();
        var store = Lc4jBench.i("lifecycle", 1) == 1 && model instanceof JvmosLc4jChatModel j ? j.store(window) : window;
        Support support = AiServices.builder(Support.class).streamingChatModel(model)
                .systemMessageProvider(id -> "You are the order-support assistant of ACME Shop. Use the tools to look up orders and to refund them. Answer in one or two sentences.")
                .chatMemoryProvider(id -> MessageWindowChatMemory.builder().id(id).maxMessages(30).chatMemoryStore(store).build())
                .tools(new OrderTools()).build();

        List<String> ids = new ArrayList<>(new TreeSet<>(ORDERS.keySet()));
        AtomicInteger answeredStatus = new AtomicInteger(), answeredRefund = new AtomicInteger(), failed = new AtomicInteger();
        ConcurrentLinkedQueue<String> sample = new ConcurrentLinkedQueue<>();
        long t0 = System.nanoTime();
        List<Thread> ts = new ArrayList<>();
        for (int k = 0; k < n; k++) {
            int kk = k;
            ts.add(Thread.ofVirtual().start(() -> {
                String cid = "t" + kk; Order o = ORDERS.get(ids.get(kk));
                try {
                    Thread.sleep(kk * 150L);
                    String a1 = turn(support, cid, "Hi, what is the status of my order " + o.id() + "?");
                    if (a1.toLowerCase().contains(o.status())) answeredStatus.incrementAndGet();
                    if (kk < 3) sample.add(cid + "/1: " + a1.replace('\n', ' '));
                    if (kk % 2 == 0) {
                        double amt = Math.round(o.amount() / 2);
                        String a2 = turn(support, cid, "Please refund " + amt + " USD of it.");
                        if (refunded.contains(o.id())) answeredRefund.incrementAndGet();
                        if (kk < 3) sample.add(cid + "/2: " + a2.replace('\n', ' '));
                    }
                } catch (Exception e) { failed.incrementAndGet(); System.err.println(cid + ": " + e); }
                finally { support.getChatMemory(cid).clear(); support.evictChatMemory(cid); }
            }));
        }
        for (Thread t : ts) t.join();
        double wall = (System.nanoTime() - t0) / 1e9;
        String extra = model instanceof JvmosLc4jChatModel j ? " " + j.stats() : "";
        System.out.printf(Locale.ROOT, "RESULT tools engine=%s conversations=%d failed=%d status_correct=%d/%d refund_done=%d/%d lookups=%d refunds=%d bad_args=%d wall_s=%.1f%s%n",
                Lc4jBench.s("engine", "jvmos"), n, failed.get(), answeredStatus.get(), n, answeredRefund.get(), (n + 1) / 2, lookups.get(), refunds.get(), badArgs.get(), wall, extra);
        sample.forEach(System.out::println);
        if (model instanceof AutoCloseable c) c.close();
        System.exit(0);
    }

    static String turn(Support s, String cid, String q) throws Exception {
        CompletableFuture<String> f = new CompletableFuture<>();
        StringBuilder b = new StringBuilder();
        s.chat(cid, q).onPartialResponse(b::append).onCompleteResponse(x -> f.complete(x.aiMessage().text() == null ? b.toString() : x.aiMessage().text()))
                .onError(f::completeExceptionally).start();
        return f.get(120, TimeUnit.SECONDS);
    }
}
