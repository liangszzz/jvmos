// V7 shim: the only C in V7. It hides the by-value parameter structs of llama.h (llama_model_params,
// llama_context_params), whose layout changes between llama.cpp versions, behind plain-argument functions.
// Everything else is called from Java through FFM directly.
#include "llama.h"
#include "ggml-backend.h"
#include <stdio.h>
#include <string.h>

#ifdef _WIN32
#define SHIM __declspec(dllexport)
#else
#define SHIM __attribute__((visibility("default")))
#endif

static int g_verbose = 0;
static void quiet_log(enum ggml_log_level level, const char * text, void * ud) {
    (void) ud;
    if (g_verbose || level >= GGML_LOG_LEVEL_WARN) fputs(text, stderr);
}

SHIM void v7_init(int verbose, const char * backend_dir) {
    g_verbose = verbose;
    llama_log_set(quiet_log, NULL);
    if (backend_dir && *backend_dir) ggml_backend_load_all_from_path(backend_dir); else ggml_backend_load_all();
    llama_backend_init();
}

SHIM struct llama_model * v7_load_model(const char * path, int n_gpu_layers) {
    struct llama_model_params p = llama_model_default_params();
    p.n_gpu_layers = n_gpu_layers;
    return llama_model_load_from_file(path, p);
}

// kv_unified = 0: llama.cpp splits n_ctx into n_seq_max equal streams (llama-server / java-llama.cpp slots).
// kv_unified = 1: one pool of n_ctx cells shared by all sequences, allocated per token.
SHIM struct llama_context * v7_new_context(struct llama_model * model, unsigned n_ctx, unsigned n_batch,
                                           unsigned n_ubatch, unsigned n_seq_max, int n_threads,
                                           int kv_unified, int flash_attn) {
    struct llama_context_params p = llama_context_default_params();
    p.n_ctx = n_ctx;
    p.n_batch = n_batch;
    p.n_ubatch = n_ubatch;
    p.n_seq_max = n_seq_max;
    p.n_threads = n_threads;
    p.n_threads_batch = n_threads;
    p.kv_unified = kv_unified != 0;
    p.flash_attn_type = flash_attn ? LLAMA_FLASH_ATTN_TYPE_ENABLED : LLAMA_FLASH_ATTN_TYPE_DISABLED;
    p.no_perf = 1;
    return llama_init_from_model(model, p);
}

// free / total memory of device i (0 = first GPU if any); returns 0 if there is no such device
SHIM int v7_dev_memory(int i, size_t * free_b, size_t * total_b) {
    int k = 0;
    for (size_t d = 0; d < ggml_backend_dev_count(); d++) {
        ggml_backend_dev_t dev = ggml_backend_dev_get(d);
        if (ggml_backend_dev_type(dev) != GGML_BACKEND_DEVICE_TYPE_GPU) continue;
        if (k++ == i) { ggml_backend_dev_memory(dev, free_b, total_b); return 1; }
    }
    *free_b = *total_b = 0;
    return 0;
}

// ---------------------------------------------------------------- V8: training
#include "ggml-opt.h"
#include <stdlib.h>

// writable = 1: load without mmap so the optimizer can update the weights in place (as llama.cpp's finetune does)
SHIM struct llama_model * v7_load_model_ex(const char * path, int n_gpu_layers, int writable) {
    struct llama_model_params p = llama_model_default_params();
    p.n_gpu_layers = n_gpu_layers;
    if (writable) p.load_mode = LLAMA_LOAD_MODE_NONE;
    return llama_model_load_from_file(path, p);
}

// training context: one sequence of n_ctx tokens per ubatch (gradients reach K/V only if n_ubatch == n_ctx),
// F32 KV cache (OUT_PROD has no F16 backward), no flash attention (no backward pass)
SHIM struct llama_context * v7_new_train_context(struct llama_model * model, unsigned n_ctx, int n_threads) {
    struct llama_context_params p = llama_context_default_params();
    p.n_ctx = n_ctx; p.n_batch = n_ctx; p.n_ubatch = n_ctx; p.n_seq_max = 1;
    p.n_threads = n_threads; p.n_threads_batch = n_threads;
    p.type_k = GGML_TYPE_F32; p.type_v = GGML_TYPE_F32;
    p.flash_attn_type = LLAMA_FLASH_ATTN_TYPE_DISABLED;
    p.no_perf = 1;
    return llama_init_from_model(model, p);
}

// only F32 tensors whose name contains one of the comma-separated substrings are trained
static char g_train_names[512];
static bool v7_param_filter(const struct ggml_tensor * t, void * ud) {
    (void) ud;
    char buf[512]; strncpy(buf, g_train_names, sizeof(buf) - 1); buf[sizeof(buf) - 1] = 0;
    for (char * tok = strtok(buf, ","); tok; tok = strtok(NULL, ","))
        if (strstr(t->name, tok)) return true;
    return false;
}
static struct ggml_opt_optimizer_params g_opt;
static struct ggml_opt_optimizer_params v7_opt_pars(void * ud) { (void) ud; return g_opt; }

SHIM void v7_opt_init(struct llama_context * ctx, struct llama_model * model, const char * names, float lr) {
    strncpy(g_train_names, names, sizeof(g_train_names) - 1);
    g_opt = ggml_opt_get_default_optimizer_params(NULL);
    g_opt.adamw.alpha = lr; g_opt.adamw.wd = 0.0f;
    struct llama_opt_params o;
    memset(&o, 0, sizeof(o));
    o.n_ctx_train = 0;
    o.param_filter = v7_param_filter; o.param_filter_ud = NULL;
    o.get_opt_pars = v7_opt_pars; o.get_opt_pars_ud = NULL;
    o.optimizer_type = GGML_OPT_OPTIMIZER_TYPE_ADAMW;
    llama_opt_init(ctx, model, o);
}

// one optimizer step on n_seq sequences of n_ctx+1 tokens (next-token labels); returns the mean training loss
SHIM double v7_train_step(struct llama_context * ctx, const int * tokens, int n_seq, int n_ctx) {
    ggml_opt_dataset_t ds = ggml_opt_dataset_init(GGML_TYPE_I32, GGML_TYPE_I32, n_ctx, n_ctx, n_seq, 1);
    int * data = (int *) ggml_opt_dataset_data(ds)->data;
    int * labels = (int *) ggml_opt_dataset_labels(ds)->data;
    for (int s = 0; s < n_seq; s++) {
        memcpy(data + (size_t) s * n_ctx, tokens + (size_t) s * (n_ctx + 1), n_ctx * sizeof(int));
        memcpy(labels + (size_t) s * n_ctx, tokens + (size_t) s * (n_ctx + 1) + 1, n_ctx * sizeof(int));
    }
    ggml_opt_result_t rt = ggml_opt_result_init(), re = ggml_opt_result_init();
    llama_opt_epoch(ctx, ds, rt, re, n_seq, NULL, NULL);
    double loss = 0, unc = 0;
    ggml_opt_result_loss(rt, &loss, &unc);
    ggml_opt_result_free(rt); ggml_opt_result_free(re);
    ggml_opt_dataset_free(ds);
    return loss;
}

// separate deployment: the trainer publishes its weights as a GGUF file that the serving process reloads
SHIM void v7_model_save(struct llama_model * model, const char * path) { llama_model_save_to_file(model, path); }
