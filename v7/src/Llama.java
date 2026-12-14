import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static java.lang.foreign.ValueLayout.*;

/**
 * V7: FFM bindings to llama.cpp (tag b13043). Only the model/context constructors go through the small C shim
 * (native/v7shim.c), because their parameter structs are passed by value and change layout between versions.
 * Not thread-safe: one engine thread owns a context.
 */
final class Llama {
    static final Linker L = Linker.nativeLinker();
    static final Arena GLOBAL = Arena.global();
    static SymbolLookup lib;

    static MethodHandle INIT, LOAD_MODEL, NEW_CTX, DEV_MEM, GET_VOCAB, GET_MEMORY, TOKENIZE, TOKEN_TO_PIECE,
            BATCH_INIT, BATCH_CLEAR, BATCH_ADD_TOKEN, BATCH_SET_POS, BATCH_SET_OUT, PROCESS, LOGITS_ITH,
            SEQ_RM, SEQ_CP, SEQ_POS_MAX, STATE_SEQ_SIZE, STATE_SEQ_GET, STATE_SEQ_SET, IS_EOG, N_LAYER, N_HEAD,
            N_HEAD_KV, N_EMBD, N_VOCAB, N_CTX, N_CTX_SEQ, MEM_CLEAR, FREE_CTX, BATCH_FREE, MODEL_SIZE, SYNC,
            LOAD_MODEL_EX, NEW_TRAIN_CTX, OPT_INIT, TRAIN_STEP, SAVE;

    static MethodHandle fn(String name, FunctionDescriptor d) {
        return L.downcallHandle(lib.find(name).orElseThrow(() -> new IllegalStateException("missing " + name)), d);
    }

    /** libDir holds libllama + ggml libraries and the v7shim library. */
    static synchronized void load(Path libDir, boolean verbose) {
        if (lib != null) return;
        boolean win = System.getProperty("os.name").startsWith("Windows");
        String[] names = win ? new String[]{"ggml-base.dll", "ggml.dll", "llama.dll", "v7shim.dll"}
                             : new String[]{"libggml-base.so", "libggml.so", "libllama.so", "libv7shim.so"};
        SymbolLookup all = null;
        for (String n : names) {
            SymbolLookup l = SymbolLookup.libraryLookup(libDir.resolve(n), GLOBAL);
            all = all == null ? l : all.or(l);
        }
        lib = all;
        AddressLayout P = ADDRESS;
        INIT = fn("v7_init", FunctionDescriptor.ofVoid(JAVA_INT, P));
        LOAD_MODEL = fn("v7_load_model", FunctionDescriptor.of(P, P, JAVA_INT));
        NEW_CTX = fn("v7_new_context", FunctionDescriptor.of(P, P, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        DEV_MEM = fn("v7_dev_memory", FunctionDescriptor.of(JAVA_INT, JAVA_INT, P, P));
        GET_VOCAB = fn("llama_model_get_vocab", FunctionDescriptor.of(P, P));
        GET_MEMORY = fn("llama_get_memory", FunctionDescriptor.of(P, P));
        TOKENIZE = fn("llama_tokenize", FunctionDescriptor.of(JAVA_INT, P, P, JAVA_INT, P, JAVA_INT, JAVA_BOOLEAN, JAVA_BOOLEAN));
        TOKEN_TO_PIECE = fn("llama_token_to_piece", FunctionDescriptor.of(JAVA_INT, P, JAVA_INT, P, JAVA_INT, JAVA_INT, JAVA_BOOLEAN));
        BATCH_INIT = fn("llama_batch_ext_init", FunctionDescriptor.of(P, P));
        BATCH_FREE = fn("llama_batch_ext_free", FunctionDescriptor.ofVoid(P));
        BATCH_CLEAR = fn("llama_batch_ext_clear", FunctionDescriptor.ofVoid(P));
        BATCH_ADD_TOKEN = fn("llama_batch_ext_add_token", FunctionDescriptor.of(JAVA_INT, P, JAVA_INT, JAVA_INT));
        BATCH_SET_POS = fn("llama_batch_ext_set_pos", FunctionDescriptor.of(JAVA_BOOLEAN, P, JAVA_INT, P));
        BATCH_SET_OUT = fn("llama_batch_ext_set_output_logits", FunctionDescriptor.of(JAVA_BOOLEAN, P, JAVA_INT, JAVA_BOOLEAN));
        PROCESS = fn("llama_process", FunctionDescriptor.of(JAVA_INT, P, JAVA_INT, P));
        LOGITS_ITH = fn("llama_get_logits_ith", FunctionDescriptor.of(P, P, JAVA_INT));
        SEQ_RM = fn("llama_memory_seq_rm", FunctionDescriptor.of(JAVA_BOOLEAN, P, JAVA_INT, JAVA_INT, JAVA_INT));
        SEQ_CP = fn("llama_memory_seq_cp", FunctionDescriptor.ofVoid(P, JAVA_INT, JAVA_INT, JAVA_INT, JAVA_INT));
        SEQ_POS_MAX = fn("llama_memory_seq_pos_max", FunctionDescriptor.of(JAVA_INT, P, JAVA_INT));
        MEM_CLEAR = fn("llama_memory_clear", FunctionDescriptor.ofVoid(P, JAVA_BOOLEAN));
        STATE_SEQ_SIZE = fn("llama_state_seq_get_size", FunctionDescriptor.of(JAVA_LONG, P, JAVA_INT));
        STATE_SEQ_GET = fn("llama_state_seq_get_data", FunctionDescriptor.of(JAVA_LONG, P, P, JAVA_LONG, JAVA_INT));
        STATE_SEQ_SET = fn("llama_state_seq_set_data", FunctionDescriptor.of(JAVA_LONG, P, P, JAVA_LONG, JAVA_INT));
        IS_EOG = fn("llama_vocab_is_eog", FunctionDescriptor.of(JAVA_BOOLEAN, P, JAVA_INT));
        N_LAYER = fn("llama_model_n_layer", FunctionDescriptor.of(JAVA_INT, P));
        N_HEAD = fn("llama_model_n_head", FunctionDescriptor.of(JAVA_INT, P));
        N_HEAD_KV = fn("llama_model_n_head_kv", FunctionDescriptor.of(JAVA_INT, P));
        N_EMBD = fn("llama_model_n_embd", FunctionDescriptor.of(JAVA_INT, P));
        N_VOCAB = fn("llama_vocab_n_tokens", FunctionDescriptor.of(JAVA_INT, P));
        N_CTX = fn("llama_n_ctx", FunctionDescriptor.of(JAVA_INT, P));
        N_CTX_SEQ = fn("llama_n_ctx_seq", FunctionDescriptor.of(JAVA_INT, P));
        FREE_CTX = fn("llama_free", FunctionDescriptor.ofVoid(P));
        MODEL_SIZE = fn("llama_model_size", FunctionDescriptor.of(JAVA_LONG, P));
        SYNC = fn("llama_synchronize", FunctionDescriptor.ofVoid(P));
        LOAD_MODEL_EX = fn("v7_load_model_ex", FunctionDescriptor.of(P, P, JAVA_INT, JAVA_INT));
        NEW_TRAIN_CTX = fn("v7_new_train_context", FunctionDescriptor.of(P, P, JAVA_INT, JAVA_INT));
        OPT_INIT = fn("v7_opt_init", FunctionDescriptor.ofVoid(P, P, P, JAVA_FLOAT));
        TRAIN_STEP = fn("v7_train_step", FunctionDescriptor.of(JAVA_DOUBLE, P, P, JAVA_INT, JAVA_INT));
        SAVE = fn("v7_model_save", FunctionDescriptor.ofVoid(P, P));
        try { INIT.invokeExact(verbose ? 1 : 0, GLOBAL.allocateFrom(libDir.toString())); } catch (Throwable t) { throw new RuntimeException(t); }
    }

    // ---- model ----
    final MemorySegment model, vocab;
    final int nLayer, nHead, nHeadKv, nEmbd, nVocab;

    Llama(Path gguf, int nGpuLayers) { this(gguf, nGpuLayers, false); }

    /** writable: load without mmap so a training context can update F32 weights in place */
    Llama(Path gguf, int nGpuLayers, boolean writable) {
        try {
            model = (MemorySegment) LOAD_MODEL_EX.invokeExact(GLOBAL.allocateFrom(gguf.toString()), nGpuLayers, writable ? 1 : 0);
            if (model.address() == 0) throw new IllegalStateException("cannot load " + gguf);
            vocab = (MemorySegment) GET_VOCAB.invokeExact(model);
            nLayer = (int) N_LAYER.invokeExact(model);
            nHead = (int) N_HEAD.invokeExact(model);
            nHeadKv = (int) N_HEAD_KV.invokeExact(model);
            nEmbd = (int) N_EMBD.invokeExact(model);
            nVocab = (int) N_VOCAB.invokeExact(vocab);
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    void save(Path gguf) { try { SAVE.invokeExact(model, GLOBAL.allocateFrom(gguf.toString())); } catch (Throwable t) { throw new RuntimeException(t); } }

    long modelBytes() { try { return (long) MODEL_SIZE.invokeExact(model); } catch (Throwable t) { throw new RuntimeException(t); } }

    /** K+V bytes per token for an f16 cache: layers x 2 x kv_heads x head_dim x 2 bytes. */
    long kvBytesPerToken() { return (long) nLayer * 2 * nHeadKv * (nEmbd / nHead) * 2; }

    int[] tokenize(String text) {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        try (Arena a = Arena.ofConfined()) {
            MemorySegment s = a.allocate(b.length + 1);
            MemorySegment.copy(b, 0, s, JAVA_BYTE, 0, b.length);
            int cap = b.length + 16;
            MemorySegment out = a.allocate(JAVA_INT, cap);
            int n = (int) TOKENIZE.invokeExact(vocab, s, b.length, out, cap, false, true);
            if (n < 0) throw new IllegalStateException("tokenize " + n);
            return out.asSlice(0, 4L * n).toArray(JAVA_INT);
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    String piece(int tok) {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment buf = a.allocate(64);
            int n = (int) TOKEN_TO_PIECE.invokeExact(vocab, tok, buf, 64, 0, true);
            return n <= 0 ? "" : new String(buf.asSlice(0, n).toArray(JAVA_BYTE), StandardCharsets.UTF_8);
        } catch (Throwable t) { throw new RuntimeException(t); }
    }

    boolean isEog(int tok) { try { return (boolean) IS_EOG.invokeExact(vocab, tok); } catch (Throwable t) { throw new RuntimeException(t); } }

    static long[] gpuMemory() {
        try (Arena a = Arena.ofConfined()) {
            MemorySegment f = a.allocate(JAVA_LONG), t = a.allocate(JAVA_LONG);
            int ok = (int) DEV_MEM.invokeExact(0, f, t);
            return ok == 0 ? null : new long[]{f.get(JAVA_LONG, 0), t.get(JAVA_LONG, 0)};
        } catch (Throwable e) { throw new RuntimeException(e); }
    }

    // ---- training (V8) ----
    /** A training context on this model: shares the weights; trains the F32 tensors whose names contain one of names. */
    final class Trainer {
        final MemorySegment ctx; final int nCtx; final MemorySegment buf;
        Trainer(int nCtx, int threads, String names, float lr, int maxSeq) {
            this.nCtx = nCtx;
            try {
                ctx = (MemorySegment) NEW_TRAIN_CTX.invokeExact(model, nCtx, threads);
                if (ctx.address() == 0) throw new IllegalStateException("cannot create training context");
                OPT_INIT.invokeExact(ctx, model, GLOBAL.allocateFrom(names), lr);
            } catch (Throwable t) { throw new RuntimeException(t); }
            buf = GLOBAL.allocate(JAVA_INT, (long) maxSeq * (nCtx + 1));
        }
        /** one AdamW step on seqs (each nCtx+1 tokens); returns the training loss */
        double step(int[][] seqs) {
            for (int s = 0; s < seqs.length; s++) MemorySegment.copy(seqs[s], 0, buf, JAVA_INT, 4L * s * (nCtx + 1), nCtx + 1);
            try { return (double) TRAIN_STEP.invokeExact(ctx, buf, seqs.length, nCtx); } catch (Throwable t) { throw new RuntimeException(t); }
        }
    }

    // ---- context ----
    final class Ctx implements AutoCloseable {
        final MemorySegment ctx, mem, batch;
        final MemorySegment posBuf = GLOBAL.allocate(JAVA_INT);
        final int nCtx, nCtxSeq;

        Ctx(int nCtx, int nBatch, int nUbatch, int nSeqMax, int threads, boolean unified, boolean flash) {
            try {
                ctx = (MemorySegment) NEW_CTX.invokeExact(model, nCtx, nBatch, nUbatch, nSeqMax, threads, unified ? 1 : 0, flash ? 1 : 0);
                if (ctx.address() == 0) throw new IllegalStateException("cannot create context");
                mem = (MemorySegment) GET_MEMORY.invokeExact(ctx);
                batch = (MemorySegment) BATCH_INIT.invokeExact(ctx);
                this.nCtx = (int) N_CTX.invokeExact(ctx);
                this.nCtxSeq = (int) N_CTX_SEQ.invokeExact(ctx);
            } catch (Throwable t) { throw new RuntimeException(t); }
        }

        void clearBatch() { try { BATCH_CLEAR.invokeExact(batch); } catch (Throwable t) { throw new RuntimeException(t); } }

        /** adds one token at position pos of seq; returns its batch index */
        int add(int seq, int tok, int pos, boolean logits) {
            try {
                int idx = (int) BATCH_ADD_TOKEN.invokeExact(batch, seq, tok);
                if (idx < 0) throw new IllegalStateException("batch add " + idx);
                posBuf.set(JAVA_INT, 0, pos);
                boolean ok = (boolean) BATCH_SET_POS.invokeExact(batch, idx, posBuf);
                if (logits) ok &= (boolean) BATCH_SET_OUT.invokeExact(batch, idx, true);
                if (!ok) throw new IllegalStateException("batch set");
                return idx;
            } catch (Throwable t) { throw new RuntimeException(t); }
        }

        /** 0 ok, 1 no KV slot, other: error (see llama_decode) */
        int decode() { try { return (int) PROCESS.invokeExact(ctx, 1, batch); } catch (Throwable t) { throw new RuntimeException(t); } }

        void sync() { try { SYNC.invokeExact(ctx); } catch (Throwable t) { throw new RuntimeException(t); } }

        /** logits of the i-th batch entry, as a view on native memory (no copy) */
        MemorySegment logits(int idx) {
            try { return ((MemorySegment) LOGITS_ITH.invokeExact(ctx, idx)).reinterpret(4L * nVocab); }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        void seqRm(int seq) { try { boolean b = (boolean) SEQ_RM.invokeExact(mem, seq, -1, -1); } catch (Throwable t) { throw new RuntimeException(t); } }
        void seqRm(int seq, int p0, int p1) { try { boolean b = (boolean) SEQ_RM.invokeExact(mem, seq, p0, p1); } catch (Throwable t) { throw new RuntimeException(t); } }
        void seqCp(int src, int dst, int p0, int p1) { try { SEQ_CP.invokeExact(mem, src, dst, p0, p1); } catch (Throwable t) { throw new RuntimeException(t); } }
        int seqPosMax(int seq) { try { return (int) SEQ_POS_MAX.invokeExact(mem, seq); } catch (Throwable t) { throw new RuntimeException(t); } }

        /** copies one sequence's KV out to a host buffer (off-heap; arena owned by the caller) */
        MemorySegment saveSeq(int seq, Arena arena) {
            try {
                long n = (long) STATE_SEQ_SIZE.invokeExact(ctx, seq);
                MemorySegment buf = arena.allocate((n + 4095) / 4096 * 4096, 4096);   // V14: whole aligned blocks (O_DIRECT)
                long w = (long) STATE_SEQ_GET.invokeExact(ctx, buf, n, seq);
                if (w == 0) throw new IllegalStateException("state_seq_get");
                return buf.asSlice(0, w);
            } catch (Throwable t) { throw new RuntimeException(t); }
        }

        boolean restoreSeq(int seq, MemorySegment buf) {
            try { return (long) STATE_SEQ_SET.invokeExact(ctx, buf, buf.byteSize(), seq) > 0; }
            catch (Throwable t) { throw new RuntimeException(t); }
        }

        @Override public void close() {
            try { BATCH_FREE.invokeExact(batch); FREE_CTX.invokeExact(ctx); } catch (Throwable t) { throw new RuntimeException(t); }
        }
    }
}
