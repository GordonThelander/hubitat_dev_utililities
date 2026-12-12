// Times this GHASH against the plain bit-by-bit one, at the payload sizes a Tuya 3.5
// frame actually uses.
//
// Measuring this naively gives nonsense. An earlier version timed one size at a time and
// reported LARGER payloads as faster, because the JIT kept warming as the run went on.
// So: both implementations are warmed on every size first, the first timed round at each
// size is discarded as still warming, the two are then timed in
// alternating rounds so drift hits them equally, and the MEDIAN round is reported rather
// than the mean, which one slow round would otherwise dominate.
//
// Even so, treat the FIRST row with suspicion: whichever size is measured first carries
// a warm-up penalty that survived every warm-up I tried. Running the sizes in the other
// order moved the penalty to the other end of the table rather than to another size.
//
//   groovy test/Bench.groovy [path-to-old-implementation]

def loadLibrary(String path) {
    String src = new File(path).text.replaceFirst(/(?s)^library\s*\(.*?\)\s*/, '')
    return new GroovyShell().parse(src)
}

def fast = loadLibrary('tuyaGcm.groovy')
def slow = args.length > 0 ? loadLibrary(args[0]) : null

byte[] key = new byte[16]
byte[] iv = new byte[12]
byte[] aad = new byte[14]          // a Tuya 3.5 header is 14 bytes of AAD
int reps = 200
int rounds = 7
List sizes = [32, 96, 256, 512]

long median(List<Long> xs) {
    List<Long> s = new ArrayList<Long>(xs)
    Collections.sort(s)
    return s[(int) (s.size() / 2)]
}

// The result is folded into a sink that gets printed. Without that the compiler is free
// to notice nothing reads the ciphertext and delete the work altogether, which it did:
// an earlier run of this benchmark had the slower implementation finishing four GHASH
// multiplies in less time than one multiply takes.
@groovy.transform.Field
long sink = 0L

long timeOne(impl, byte[] key2, byte[] iv2, byte[] pt, byte[] aad2, int n) {
    long t0 = System.nanoTime()
    for (int i = 0; i < n; i++) {
        List out = impl.gcmEncrypt(key2, iv2, pt, aad2)
        sink ^= (long) ((byte[]) out[1])[0]
    }
    return (System.nanoTime() - t0) / n / 1000
}

sizes.each { int n ->
    byte[] pt = new byte[n]
    for (int i = 0; i < 400; i++) {
        sink ^= (long) ((byte[]) fast.gcmEncrypt(key, iv, pt, aad)[1])[0]
        if (slow) { sink ^= (long) ((byte[]) slow.gcmEncrypt(key, iv, pt, aad)[1])[0] }
    }
}

println slow ? 'payload   this library   bit-by-bit   speed-up' : 'payload   this library'
sizes.each { int n ->
    byte[] pt = new byte[n]
    List<Long> fastRuns = []
    List<Long> slowRuns = []
    for (int r = 0; r <= rounds; r++) {
        long f1 = timeOne(fast, key, iv, pt, aad, reps)
        long s1 = slow ? timeOne(slow, key, iv, pt, aad, reps) : 0L
        if (r == 0) { continue }   // the first round at each size is still warming
        fastRuns << f1
        if (slow) { slowRuns << s1 }
    }
    long f = median(fastRuns)
    if (slow) {
        long s = median(slowRuns)
        println String.format('%5d B %10d us %11d us %9.1fx', n, f, s, s / (double) Math.max(f, 1))
    } else {
        println String.format('%5d B %10d us', n, f)
    }
}

println ""
println "(checksum ${sink & 0xFFL}, printed only so the work cannot be optimised away)"
