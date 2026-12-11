# Reference (Python) greedy decoder for omid1989ahmadi/marian-en-fa onnx-int8, used only to
# cross-check the Kotlin implementation and to measure translation latency on the build host.
import sys, time, json, numpy as np, onnxruntime as ort
from tokenizers import Tokenizer
d = sys.argv[1]
opts = ort.SessionOptions(); opts.intra_op_num_threads = 2
enc = ort.InferenceSession(f"{d}/encoder_model_quantized.onnx", opts)
dec = ort.InferenceSession(f"{d}/decoder_model_quantized.onnx", opts)
decp = ort.InferenceSession(f"{d}/decoder_with_past_model_quantized.onnx", opts)
tok = Tokenizer.from_file(f"{d}/tokenizer_source.json")
vocab = {i: p for p, i in json.load(open(f"{d}/vocab.json")).items()}
def translate(text, max_len=128):
    ids = tok.encode(text).ids[:127] + [2]
    a = np.array([ids], dtype=np.int64); m = np.ones_like(a)
    h = enc.run(None, {"input_ids": a, "attention_mask": m})[0]
    out = dec.run(None, {"encoder_attention_mask": m, "input_ids": np.array([[0]], dtype=np.int64), "encoder_hidden_states": h})
    names = [o.name for o in dec.get_outputs()]
    past = {n.replace("present", "past_key_values"): v for n, v in zip(names[1:], out[1:])}
    res = []
    logits = out[0][0, -1]
    for _ in range(max_len):
        logits[0] = -np.inf
        t = int(np.argmax(logits))
        if t == 2: break
        res.append(t)
        o = decp.run(None, {"encoder_attention_mask": m, "input_ids": np.array([[t]], dtype=np.int64), **past})
        pn = [x.name for x in decp.get_outputs()]
        for n, v in zip(pn[1:], o[1:]): past[n.replace("present", "past_key_values")] = v
        logits = o[0][0, -1]
    return ids, res, "".join(vocab[t] for t in res).replace("\u2581", " ").strip()
sents = [l.strip() for l in open(sys.argv[2]) if l.strip()]
translate("warm up")
for s in sents:
    t0 = time.perf_counter(); ids, res, fa = translate(s); dt = (time.perf_counter() - t0) * 1000
    print(json.dumps({"en": s, "src_ids": ids, "out_ids": res, "fa": fa, "ms": round(dt, 1)}, ensure_ascii=False))
