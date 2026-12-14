"""V8: copy a GGUF, converting the tensors that match a regex to F32 so llama.cpp's optimizer can train them
(llama_opt_init only marks F32 tensors trainable; llama-quantize does not up-convert F16 to F32).

usage: python make_train_gguf.py GGUF_PY_DIR IN.gguf OUT.gguf REGEX
"""
import re
import sys

sys.path.insert(0, sys.argv[1])
import types  # noqa: E402
sys.modules.setdefault("yaml", types.ModuleType("yaml"))   # gguf-py imports yaml only for model-card metadata
import numpy as np  # noqa: E402
import gguf  # noqa: E402

src, dst, pat = sys.argv[2], sys.argv[3], re.compile(sys.argv[4])
r = gguf.GGUFReader(src)
arch = r.fields["general.architecture"].contents()
w = gguf.GGUFWriter(dst, arch)
for name, field in r.fields.items():
    if name.startswith("GGUF.") or name == "general.architecture":
        continue
    vtype = field.types[0]
    if vtype == gguf.GGUFValueType.ARRAY:
        w.add_key_value(name, field.contents(), vtype, sub_type=field.types[-1])
    else:
        w.add_key_value(name, field.contents(), vtype)
n_conv = 0
for t in r.tensors:
    shape = tuple(reversed([int(x) for x in t.shape]))           # GGUF stores ne0 first
    if pat.search(t.name) and t.tensor_type == gguf.GGMLQuantizationType.F16:
        data = np.asarray(t.data).reshape(shape).astype(np.float32)
        w.add_tensor(t.name, data)
        n_conv += 1
        print("f32:", t.name, shape)
    else:
        w.add_tensor(t.name, np.asarray(t.data), raw_shape=shape if t.tensor_type in (gguf.GGMLQuantizationType.F16, gguf.GGMLQuantizationType.F32) else None,
                     raw_dtype=t.tensor_type)
w.write_header_to_file()
w.write_kv_data_to_file()
w.write_tensors_to_file()
w.close()
print(f"converted {n_conv} tensors to F32 -> {dst}")
