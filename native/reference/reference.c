/* The reference data (zf_tajweed_reference_*): the expected units of each ayah, read from an
 * expected_tj3.zfx file (FORMAT.md) as a table of its own.
 *
 * A reader, not a judge: a file or a buffer in, and per surah and ayah the unit ids and the word of
 * each unit out. It has no link to a model: nothing here is called when a model is opened or run,
 * and nothing here looks at a take. Every read is bounds-checked against the file size before use.
 *
 * One reader, fed the file's bytes in order in pieces of any size (the builder): the header first,
 * then the sections it names are copied as their bytes go by, and everything is checked at the end.
 * So a caller that holds the file one piece at a time (an SDK inflating the gzip it downloaded) never
 * has the whole file and the table in memory at once. zf_tajweed_reference_open reads its file in
 * pieces through the same builder. The units and their words are kept as ints, as the API gives them
 * (4.3 MB for the Quran).
 *
 * Read by default: the header, the ayah counts, the ayah index, the tokens and the words. The file's
 * other sections (token flags, madd entries, word forms, names) are checked to lie inside the file and
 * are otherwise not read.
 *
 * With ZF_TAJWEED_REFERENCE_ALL the reader also keeps those four sections, checks every value in them,
 * and gives them out by surah and ayah: the token flags 1.1 MB, the madd entries 0.5 MB, the forms
 * 2.7 MB as the file has them, and an offset per word, about 4.6 MB more for the Quran. The checks are
 * the ones a record of an ayah (zf_tajweed_reference_ayah_json) relies on:
 *   - each ayah is its words in order, a word bar between two words and nowhere else, every word with
 *     at least one unit; a word bar has no flags and no madd entry;
 *   - the token flags in range; a madd entry inside its ayah, with its class and kind, sorted by unit,
 *     one per unit, and the class in the unit's flags exactly where an entry is;
 *   - every word's forms whole: token ids of units (never the blank, the word bar or <foreign>), a
 *     string of the word, a mode of 0 to 3 that is plain exactly when the form ends in wasl, a wajh
 *     name the table has; the word's own forms first, then its cross-ayah forms, which only the first
 *     word (starting in wasl, read on from the previous ayah) and the last word (ending in wasl, read
 *     on into the next) have; on an ayah of one word each cross-ayah form is in wasl on one side only,
 *     so its side is never in doubt;
 *   - the names: printable ASCII without quote or backslash, so a record needs no escaping.
 *
 * It compiles on its own with zf_tajweed.h, for an SDK that takes the reader without the rest of the
 * library. */
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "zf_tajweed.h"

#define ZFX_MAGIC "ZFTJEXP1"
#define ZFX_HEADER 160
#define ZFX_AYAH_REC 20
#define ZFX_MADD_REC 8
#define ZFX_BAR 1      /* the word bar "|" in tokens.txt */
#define ZFX_FOREIGN 37 /* <foreign> in tokens.txt: never in a table */
#define ZFX_PIECE 65536

struct ZfTajweedReference {
  int n_surah, n_ayah;
  int *surah_first;               /* [n_surah + 1]: index of the surah's first ayah */
  int *unit, *word;               /* [n_units] each, all ayahs together (one allocation) */
  int *a_off, *a_count, *a_words; /* [n_ayah] each (one allocation): first unit, units, words */
  unsigned char tokens_sha[32];
  /* ZF_TAJWEED_REFERENCE_ALL only (else NULL and 0) */
  int all;
  uint16_t *flags;                  /* [n_units]: the token flags */
  unsigned char *madd;              /* [n_madd * 8]: the madd records as the file has them */
  unsigned char *forms;             /* [forms_size]: the forms section as the file has them */
  size_t forms_size;
  int *a_madd, *a_n_madd, *a_word0; /* [n_ayah] each (one allocation): first madd entry, entries, first word */
  uint32_t *w_off;                  /* [all words]: each word's byte offset in forms */
  int n_names;
  char **names;                     /* [n_names + 1], names[0] NULL; the bytes in name_bytes, each NUL-terminated */
  char *name_bytes;
};

struct ZfTajweedReferenceBuilder {
  size_t size, at; /* the file's size, bytes put so far */
  unsigned char head[ZFX_HEADER];
  int head_done;
  unsigned options;
  const char *error; /* the first refusal, then every put fails */
  uint32_t off[8];
  uint64_t need[8]; /* each section's bytes the header promises (the names: its count) */
  uint64_t take[8]; /* each section's bytes copied as they go by (0: not kept) */
  uint32_t n_surah, n_ayah, n_tok, n_madd, forms_bytes;
  unsigned char *counts, *index; /* sections 0 and 1 as the file has them, until the end */
  unsigned char *names;          /* section 7 to the end of the file (ZF_TAJWEED_REFERENCE_ALL), until the end */
  ZfTajweedReference *r;
};

static uint32_t rd32(const unsigned char *p) {
  return (uint32_t)p[0] | (uint32_t)p[1] << 8 | (uint32_t)p[2] << 16 | (uint32_t)p[3] << 24;
}
static unsigned rd16(const unsigned char *p) { return (unsigned)p[0] | (unsigned)p[1] << 8; }

void zf_tajweed_reference_close(ZfTajweedReference *r) {
  if (!r) return;
  free(r->surah_first);
  free(r->unit);
  free(r->a_off);
  free(r->flags);
  free(r->madd);
  free(r->forms);
  free(r->a_madd);
  free(r->w_off);
  free(r->names);
  free(r->name_bytes);
  free(r);
}

void zf_tajweed_reference_build_abort(ZfTajweedReferenceBuilder *b) {
  if (!b) return;
  free(b->counts);
  free(b->index);
  free(b->names);
  zf_tajweed_reference_close(b->r);
  free(b);
}

ZfTajweedReferenceBuilder *zf_tajweed_reference_build_begin(size_t size, unsigned options) {
  ZfTajweedReferenceBuilder *b = (ZfTajweedReferenceBuilder *)calloc(1, sizeof *b);
  if (b) {
    b->size = size;
    b->options = options;
  }
  return b;
}

static int refuse(ZfTajweedReferenceBuilder *b, const char *msg) {
  if (!b->error) b->error = msg;
  return -1;
}

/* the header, once its 160 bytes are in: the checks that need nothing else, and the tables made */
static int take_header(ZfTajweedReferenceBuilder *b) {
  const unsigned char *data = b->head;
  if (memcmp(data, ZFX_MAGIC, 8)) return refuse(b, "reference data: not a ZFTJEXP1 file");
  if (rd32(data + 8) != 1) return refuse(b, "reference data: unsupported version");
  if (rd32(data + 12) != ZFX_HEADER || rd32(data + 16) != b->size)
    return refuse(b, "reference data: header or size mismatch (truncated?)");
  const uint32_t n_surah = rd32(data + 20), n_ayah = rd32(data + 24), n_tok = rd32(data + 28), n_madd = rd32(data + 32),
                 forms_bytes = rd32(data + 36);
  if (n_surah == 0 || n_surah > 1000 || n_ayah == 0 || n_ayah > 100000 || n_tok > 50000000 || n_madd > n_tok)
    return refuse(b, "reference data: implausible counts");
  for (int i = 0; i < 8; ++i) b->off[i] = rd32(data + 104 + 4 * i);
  /* ayah counts, ayah index, tokens, words, token flags, madd, forms, names */
  const uint64_t need[8] = {(uint64_t)n_surah * 2, (uint64_t)n_ayah * ZFX_AYAH_REC, n_tok, n_tok,
                            (uint64_t)n_tok * 2, (uint64_t)n_madd * ZFX_MADD_REC, forms_bytes, 4};
  for (int i = 0; i < 8; ++i) {
    b->need[i] = need[i];
    if (b->off[i] < ZFX_HEADER || (uint64_t)b->off[i] + need[i] > b->size)
      return refuse(b, "reference data: a section lies outside the file");
  }
  const int all = (b->options & ZF_TAJWEED_REFERENCE_ALL) != 0;
  for (int i = 0; i < 8; ++i) b->take[i] = i < 4 || (all && i < 7) ? need[i] : 0;
  /* the names: a count, then each name's length and bytes, so they run to the end of the section and the writer puts
   * them last: everything from the section's offset to the end of the file is taken, and read by the count */
  if (all) b->take[7] = (uint64_t)b->size - b->off[7];
  b->n_surah = n_surah;
  b->n_ayah = n_ayah;
  b->n_tok = n_tok;
  b->n_madd = n_madd;
  b->forms_bytes = forms_bytes;
  ZfTajweedReference *r = b->r = (ZfTajweedReference *)calloc(1, sizeof *r);
  if (!r) return refuse(b, "out of memory");
  r->n_surah = (int)n_surah;
  r->n_ayah = (int)n_ayah;
  memcpy(r->tokens_sha, data + 72, 32);
  r->surah_first = (int *)malloc(sizeof(int) * ((size_t)n_surah + 1));
  r->unit = (int *)malloc(sizeof(int) * 2 * ((size_t)n_tok + 1));
  r->a_off = (int *)malloc(sizeof(int) * 3 * (size_t)n_ayah);
  b->counts = (unsigned char *)malloc((size_t)need[0]);
  b->index = (unsigned char *)malloc((size_t)need[1]);
  if (!r->surah_first || !r->unit || !r->a_off || !b->counts || !b->index) return refuse(b, "out of memory");
  r->word = r->unit + n_tok + 1;
  r->a_count = r->a_off + n_ayah;
  r->a_words = r->a_count + n_ayah;
  if (all) {
    r->flags = (uint16_t *)malloc(sizeof(uint16_t) * ((size_t)n_tok + 1));
    r->madd = (unsigned char *)malloc((size_t)need[5] + 1);
    r->forms = (unsigned char *)malloc((size_t)forms_bytes + 1);
    r->forms_size = forms_bytes;
    r->a_madd = (int *)malloc(sizeof(int) * 3 * (size_t)n_ayah);
    b->names = (unsigned char *)malloc((size_t)b->take[7] + 1);
    if (!r->flags || !r->madd || !r->forms || !r->a_madd || !b->names) return refuse(b, "out of memory");
    r->a_n_madd = r->a_madd + n_ayah;
    r->a_word0 = r->a_n_madd + n_ayah;
  }
  return 0;
}

int zf_tajweed_reference_build_put(ZfTajweedReferenceBuilder *b, const void *bytes, size_t n) {
  if (!b) return -1;
  if (b->error) return -1;
  if (!bytes && n) return refuse(b, "reference data: no bytes");
  if (n > b->size - b->at) return refuse(b, "reference data: header or size mismatch (truncated?)");
  const unsigned char *p = (const unsigned char *)bytes;
  const size_t at = b->at;
  b->at += n;
  if (at < ZFX_HEADER) {
    const size_t k = n < ZFX_HEADER - at ? n : ZFX_HEADER - at;
    memcpy(b->head + at, p, k); /* bounded: k <= ZFX_HEADER - at */
    if (at + k == ZFX_HEADER && take_header(b)) return -1;
    b->head_done = at + k == ZFX_HEADER;
  }
  if (!b->head_done) return 0;
  /* the bytes of the kept sections in [at, at + n): sections 0 to 3, and with ZF_TAJWEED_REFERENCE_ALL 4 to 7 (the
   * units and words widened to int as they go by; the token flags land in the table's u16 array as the file's bytes,
   * and are read in place at the end) */
  ZfTajweedReference *r = b->r;
  unsigned char *dst[8] = {b->counts, b->index, NULL, NULL, (unsigned char *)r->flags, r->madd, r->forms, b->names};
  for (int s = 0; s < 8; ++s) {
    if (!b->take[s]) continue;
    const uint64_t lo = b->off[s], hi = lo + b->take[s];
    const uint64_t from = at > lo ? at : lo, to = at + n < hi ? at + n : hi;
    if (from >= to) continue;
    if (s == 2 || s == 3) {
      int *w = s == 2 ? r->unit : r->word;
      for (uint64_t i = from; i < to; ++i) w[i - lo] = p[i - at]; /* bounded: inside both */
    } else {
      memcpy(dst[s] + (from - lo), p + (from - at), (size_t)(to - from)); /* bounded: inside both */
    }
  }
  return 0;
}

/* The names section (b->names, b->take[7] bytes): a u32 count, then each name as a u8 length and its bytes, each 1 to
 * 255 bytes of printable ASCII but quote and backslash. Each is copied with a NUL after it. 0, or -1 with the refusal
 * made. */
static int take_names(ZfTajweedReferenceBuilder *b) {
  ZfTajweedReference *r = b->r;
  const unsigned char *s = b->names;
  const uint64_t len = b->take[7];
  const uint32_t count = rd32(s); /* the header check put at least 4 bytes in the section */
  if (count > 65535 || (uint64_t)count > len - 4) return refuse(b, "reference data: bad wajh names");
  uint64_t k = 4, bytes = 0;
  for (uint32_t i = 0; i < count; ++i) {
    if (k + 1 > len || k + 1 + s[k] > len || s[k] == 0) return refuse(b, "reference data: bad wajh names");
    for (unsigned j = 0; j < (unsigned)s[k]; ++j) {
      const unsigned char c = s[k + 1 + j];
      if (c < 0x21 || c > 0x7E || c == '"' || c == '\\') return refuse(b, "reference data: bad wajh names");
    }
    bytes += (uint64_t)s[k] + 1;
    k += 1 + (uint64_t)s[k];
  }
  r->n_names = (int)count;
  r->names = (char **)calloc((size_t)count + 1, sizeof(char *));
  r->name_bytes = (char *)malloc((size_t)bytes + 1);
  if (!r->names || !r->name_bytes) return refuse(b, "out of memory");
  char *out = r->name_bytes;
  k = 4;
  for (uint32_t i = 1; i <= count; ++i) {
    const size_t n = s[k];
    memcpy(out, s + k + 1, n); /* bounded: k + 1 + n <= len, checked above; out holds every name and its NUL */
    out[n] = 0;
    r->names[i] = out;
    out += n + 1;
    k += 1 + n;
  }
  return 0;
}

/* One word's forms at forms[k..size), word w of an ayah of nw words: the word's flags (bit 0, a stop after it allowed;
 * no other bit), its token strings (each id a unit of a form: not the blank, the word bar or <foreign>), at least one
 * form, each naming a string of the word, a mode of 0 to 3 that is 0 exactly when the form ends in wasl, no bit above
 * bit 5, a wajh name the table has, and the cross-ayah rules (the file's header comment). The offset after the word, or
 * 0 when the bytes are not that. */
static size_t word_span(const unsigned char *f, size_t size, size_t k, int n_names, int w, int nw) {
  if (k + 2 > size || (f[k] & 0xFE)) return 0;
  const unsigned ns = f[k + 1];
  k += 2;
  for (unsigned i = 0; i < ns; ++i) {
    if (k + 1 > size) return 0;
    const size_t n = f[k];
    k += 1;
    if (n > size - k) return 0;
    for (size_t t = 0; t < n; ++t)
      if (f[k + t] <= ZFX_BAR || f[k + t] >= ZFX_FOREIGN) return 0;
    k += n;
  }
  if (k + 1 > size) return 0;
  const unsigned nf = f[k];
  k += 1;
  if (nf == 0 || 4 * (size_t)nf > size - k) return 0;
  int cross_seen = 0;
  for (unsigned i = 0; i < nf; ++i) {
    const unsigned char *x = f + k + 4 * (size_t)i;
    const unsigned ibtida = x[0] & 1, waqf = (x[0] >> 1) & 1, mode = (x[0] >> 2) & 7, cross = (x[0] >> 5) & 1;
    if (x[1] >= ns || mode > 3 || (mode == 0) != (waqf == 0) || (x[0] & 0xC0) || (int)rd16(x + 2) > n_names) return 0;
    if (!cross) {
      if (cross_seen) return 0; /* the word's own forms come first */
      continue;
    }
    cross_seen = 1;
    if (nw == 1) {
      if (!ibtida == !waqf) return 0; /* in wasl on exactly one side */
    } else if (w == 0) {
      if (ibtida) return 0; /* read on from the previous ayah */
    } else if (w == nw - 1) {
      if (waqf) return 0; /* read on into the next ayah */
    } else {
      return 0; /* a middle word has none */
    }
  }
  return k + 4 * (size_t)nf;
}

/* ZF_TAJWEED_REFERENCE_ALL: the token flags read in place and checked (FORMAT.md: bits 12 to 15 zero, each class in
 * its range), the names, and per ayah its words (the bars between them), its madd entries and its words' forms, each
 * word's offset kept. 0, or -1. */
static int take_all(ZfTajweedReferenceBuilder *b) {
  ZfTajweedReference *r = b->r;
  const unsigned char *fb = (const unsigned char *)r->flags;
  for (uint32_t i = 0; i < b->n_tok; ++i) {
    const uint16_t v = (uint16_t)(fb[2 * (size_t)i] | fb[2 * (size_t)i + 1] << 8);
    r->flags[i] = v; /* the same two bytes, read before they are written */
    if ((v >> 12) || ((v >> 2) & 3) > 2 || ((v >> 4) & 7) > 4 || ((v >> 7) & 3) > 2 || ((v >> 9) & 7) > 5)
      return refuse(b, "reference data: bad token flags");
  }
  if (take_names(b)) return -1;
  size_t words = 0;
  for (uint32_t a = 0; a < b->n_ayah; ++a) words += (size_t)r->a_words[a];
  r->w_off = (uint32_t *)malloc(sizeof(uint32_t) * (words + 1));
  if (!r->w_off) return refuse(b, "out of memory");
  size_t w = 0;
  for (uint32_t a = 0; a < b->n_ayah; ++a) {
    const int first = r->a_off[a], count = r->a_count[a], nw = r->a_words[a];
    /* the words in order, one bar between two words, every word with a unit; a bar has no flags */
    int cur = 0, units_in_word = 0, with_class = 0;
    for (int i = 0; i < count; ++i) {
      const int u = r->unit[first + i], wd = r->word[first + i];
      const uint16_t fl = r->flags[first + i];
      if (u == ZFX_BAR) {
        if (!units_in_word || wd != cur || i + 1 >= count || r->word[first + i + 1] != cur + 1 || fl)
          return refuse(b, "reference data: a word bar out of place");
        ++cur;
        units_in_word = 0;
      } else {
        if (wd != cur) return refuse(b, "reference data: a word bar out of place");
        ++units_in_word;
      }
      with_class += ((fl >> 9) & 7) != 0;
    }
    if (!units_in_word || cur != nw - 1) return refuse(b, "reference data: a word bar out of place");
    /* the madd entries */
    const unsigned char *p = b->index + (size_t)a * ZFX_AYAH_REC;
    const uint32_t mo = rd32(p + 4), fo = rd32(p + 8);
    const unsigned nm = rd16(p + 14);
    if ((uint64_t)mo + nm > b->n_madd || fo >= b->forms_bytes)
      return refuse(b, "reference data: an ayah record points outside its section");
    for (unsigned i = 0; i < nm; ++i) {
      const unsigned char *m = r->madd + (size_t)(mo + i) * ZFX_MADD_REC;
      const unsigned unit = rd16(m);
      if ((int)unit >= count || m[2] < 1 || m[2] > 5 || m[3] > 1 || (m[7] & 0xFE) ||
          (i && unit <= rd16(m - ZFX_MADD_REC)) || r->unit[first + (int)unit] == ZFX_BAR ||
          ((r->flags[first + (int)unit] >> 9) & 7) != m[2])
        return refuse(b, "reference data: a bad madd entry");
    }
    if ((unsigned)with_class != nm) return refuse(b, "reference data: a bad madd entry");
    r->a_madd[a] = (int)mo;
    r->a_n_madd[a] = (int)nm;
    r->a_word0[a] = (int)w;
    size_t k = fo;
    for (int i = 0; i < nw; ++i) {
      r->w_off[w++] = (uint32_t)k;
      k = word_span(r->forms, r->forms_size, k, r->n_names, i, nw);
      if (!k) return refuse(b, "reference data: bad word forms");
    }
  }
  r->all = 1;
  return 0;
}

ZfTajweedReference *zf_tajweed_reference_build_end(ZfTajweedReferenceBuilder *b, const char **error) {
  const char *dummy;
  if (!error) error = &dummy;
  if (!b) {
    *error = "out of memory";
    return NULL;
  }
  if (!b->error && (b->at != b->size || !b->head_done))
    refuse(b, b->size < ZFX_HEADER ? "reference data: not a ZFTJEXP1 file"
                                   : "reference data: header or size mismatch (truncated?)");
  ZfTajweedReference *r = b->r;
  if (!b->error) {
    /* surahs */
    uint32_t acc = 0;
    for (uint32_t s = 0; s < b->n_surah; ++s) {
      r->surah_first[s] = (int)acc;
      acc += rd16(b->counts + 2 * s);
    }
    r->surah_first[b->n_surah] = (int)acc;
    if (acc != b->n_ayah) refuse(b, "reference data: ayah counts do not add up");
  }
  /* units */
  for (uint32_t i = 0; !b->error && i < b->n_tok; ++i)
    if (r->unit[i] >= ZF_TAJWEED_VOCAB || r->unit[i] == ZF_TAJWEED_BLANK)
      refuse(b, "reference data: a unit outside tokens.txt");
  /* ayahs */
  for (uint32_t a = 0; !b->error && a < b->n_ayah; ++a) {
    const unsigned char *p = b->index + (size_t)a * ZFX_AYAH_REC;
    const uint32_t first = rd32(p);
    const unsigned count = rd16(p + 12), words = p[16];
    if ((uint64_t)first + count > b->n_tok || count == 0 || words == 0) {
      refuse(b, "reference data: an ayah record points outside its section");
      break;
    }
    for (unsigned i = 0; i < count; ++i)
      if (r->word[first + i] >= (int)words) {
        refuse(b, "reference data: a word id past the ayah's words");
        break;
      }
    r->a_off[a] = (int)first;
    r->a_count[a] = (int)count;
    r->a_words[a] = (int)words;
  }
  if (!b->error && (b->options & ZF_TAJWEED_REFERENCE_ALL)) take_all(b);
  if (b->error) {
    *error = b->error;
    zf_tajweed_reference_build_abort(b);
    return NULL;
  }
  b->r = NULL;
  zf_tajweed_reference_build_abort(b);
  *error = NULL;
  return r;
}

ZfTajweedReference *zf_tajweed_reference_open_memory_with(const void *bytes, size_t size, unsigned options,
                                                          const char **error) {
  const char *dummy;
  if (!error) error = &dummy;
  if (!bytes) {
    *error = "reference data: no bytes";
    return NULL;
  }
  ZfTajweedReferenceBuilder *b = zf_tajweed_reference_build_begin(size, options);
  zf_tajweed_reference_build_put(b, bytes, size);
  return zf_tajweed_reference_build_end(b, error);
}

ZfTajweedReference *zf_tajweed_reference_open_memory(const void *bytes, size_t size, const char **error) {
  return zf_tajweed_reference_open_memory_with(bytes, size, 0, error);
}

/* The file through the builder, a piece at a time: the file and the table are never in memory together. */
ZfTajweedReference *zf_tajweed_reference_open_with(const char *path, unsigned options, const char **error) {
  const char *dummy;
  if (!error) error = &dummy;
  if (!path) {
    *error = "reference data: no path";
    return NULL;
  }
  FILE *f = fopen(path, "rb");
  long size = -1;
  if (f && !fseek(f, 0, SEEK_END)) size = ftell(f);
  unsigned char *piece = size >= 0 && !fseek(f, 0, SEEK_SET) ? (unsigned char *)malloc(ZFX_PIECE) : NULL;
  if (!piece) {
    if (f) fclose(f);
    *error = "reference data: cannot read the file";
    return NULL;
  }
  ZfTajweedReferenceBuilder *b = zf_tajweed_reference_build_begin((size_t)size, options);
  int read_error = 0;
  for (;;) {
    const size_t n = fread(piece, 1, ZFX_PIECE, f);
    if (n && zf_tajweed_reference_build_put(b, piece, n)) break;
    if (n < ZFX_PIECE) {
      read_error = ferror(f) != 0;
      break;
    }
  }
  free(piece);
  fclose(f);
  if (read_error) {
    zf_tajweed_reference_build_abort(b);
    *error = "reference data: cannot read the file";
    return NULL;
  }
  return zf_tajweed_reference_build_end(b, error);
}

ZfTajweedReference *zf_tajweed_reference_open(const char *path, const char **error) {
  return zf_tajweed_reference_open_with(path, 0, error);
}

int zf_tajweed_reference_ayah_count(const ZfTajweedReference *r, int surah) {
  if (!r || surah < 1 || surah > r->n_surah) return 0;
  return r->surah_first[surah] - r->surah_first[surah - 1];
}

/* the ayah's index in the table, or -1 */
static int ayah_index(const ZfTajweedReference *r, int surah, int ayah) {
  const int n = zf_tajweed_reference_ayah_count(r, surah);
  if (ayah < 1 || ayah > n) return -1;
  return r->surah_first[surah - 1] + ayah - 1;
}

int zf_tajweed_reference_units(const ZfTajweedReference *r, int surah, int ayah, const int **units,
                               const int **word_of_unit, int *n_words) {
  const int a = ayah_index(r, surah, ayah);
  if (a < 0) return -1;
  if (units) *units = r->unit + r->a_off[a];
  if (word_of_unit) *word_of_unit = r->word + r->a_off[a];
  if (n_words) *n_words = r->a_words[a];
  return r->a_count[a];
}

const unsigned char *zf_tajweed_reference_tokens_sha256(const ZfTajweedReference *r) {
  return r ? r->tokens_sha : NULL;
}

/* ---- the other sections (ZF_TAJWEED_REFERENCE_ALL) ---- */

int zf_tajweed_reference_has_all(const ZfTajweedReference *r) { return r && r->all; }

/* the ayah's index, ZF_TAJWEED_REFERENCE_NOT_KEPT for a table opened without the other sections, or -1 */
static int ayah_all(const ZfTajweedReference *r, int surah, int ayah) {
  if (!r) return -1;
  if (!r->all) return ZF_TAJWEED_REFERENCE_NOT_KEPT;
  return ayah_index(r, surah, ayah);
}

int zf_tajweed_reference_unit_flags(const ZfTajweedReference *r, int surah, int ayah, const uint16_t **flags) {
  const int a = ayah_all(r, surah, ayah);
  if (a < 0) return a;
  if (flags) *flags = r->flags + r->a_off[a];
  return r->a_count[a];
}

static void madd_at(const ZfTajweedReference *r, int a, int i, ZfTajweedReferenceMadd *out) {
  const unsigned char *m = r->madd + (size_t)(r->a_madd[a] + i) * ZFX_MADD_REC;
  out->unit = (int)rd16(m);
  out->cls = m[2];
  out->kind = m[3];
  out->allowed = m[4];
  out->accepted = m[5];
  out->canonical = m[6];
  out->madd_letter = m[7] & 1;
}

int zf_tajweed_reference_madd(const ZfTajweedReference *r, int surah, int ayah, ZfTajweedReferenceMadd *out, int max) {
  const int a = ayah_all(r, surah, ayah);
  if (a < 0) return a;
  if (max < 0 || (max && !out)) return -1;
  const int n = r->a_n_madd[a];
  for (int i = 0; i < n && i < max; ++i) madd_at(r, a, i, out + i);
  return n;
}

/* the offset of the word's forms count (after its flags and strings), the word's flags and the offset of its strings;
 * -1 or ZF_TAJWEED_REFERENCE_NOT_KEPT. Every offset was checked at the end of the build. */
static long word_at(const ZfTajweedReference *r, int surah, int ayah, int word, unsigned *wflags, size_t *strings) {
  const int a = ayah_all(r, surah, ayah);
  if (a < 0) return a;
  if (word < 0 || word >= r->a_words[a]) return -1;
  const unsigned char *f = r->forms;
  size_t k = r->w_off[r->a_word0[a] + word];
  *wflags = f[k];
  const unsigned ns = f[k + 1];
  k += 2;
  *strings = k;
  for (unsigned i = 0; i < ns; ++i) k += 1 + (size_t)f[k];
  return (long)k;
}

int zf_tajweed_reference_word_forms(const ZfTajweedReference *r, int surah, int ayah, int word, int *stop_after) {
  unsigned wflags = 0;
  size_t strings = 0;
  const long k = word_at(r, surah, ayah, word, &wflags, &strings);
  if (k < 0) return (int)k;
  if (stop_after) *stop_after = (int)(wflags & 1);
  return r->forms[k];
}

int zf_tajweed_reference_form(const ZfTajweedReference *r, int surah, int ayah, int word, int i,
                              ZfTajweedReferenceForm *out) {
  unsigned wflags = 0;
  size_t strings = 0;
  const long k = word_at(r, surah, ayah, word, &wflags, &strings);
  if (k < 0) return (int)k;
  const unsigned char *f = r->forms;
  if (!out || i < 0 || i >= f[k]) return -1;
  const unsigned char *x = f + k + 1 + 4 * (size_t)i;
  size_t s = strings;
  for (unsigned j = 0; j < x[1]; ++j) s += 1 + (size_t)f[s];
  out->ibtida = x[0] & 1;
  out->waqf = (x[0] >> 1) & 1;
  out->mode = (x[0] >> 2) & 7;
  out->cross_ayah = (x[0] >> 5) & 1;
  out->wajh = (int)rd16(x + 2);
  out->n_units = f[s];
  out->units = f + s + 1;
  return 0;
}

int zf_tajweed_reference_cross_ayah(const ZfTajweedReference *r, int surah, int ayah, int side, int *word, int *forms,
                                    int max) {
  const int a = ayah_all(r, surah, ayah);
  if (a < 0) return a;
  if ((side != 0 && side != 1) || max < 0 || (max && !forms)) return -1;
  const int w = side == 0 ? 0 : r->a_words[a] - 1;
  const int nf = zf_tajweed_reference_word_forms(r, surah, ayah, w, NULL);
  int n = 0;
  for (int i = 0; i < nf; ++i) {
    ZfTajweedReferenceForm x;
    zf_tajweed_reference_form(r, surah, ayah, w, i, &x);
    if (!x.cross_ayah || (side == 0 ? x.ibtida : x.waqf)) continue;
    if (n < max) forms[n] = i;
    ++n;
  }
  if (word) *word = w;
  return n;
}

int zf_tajweed_reference_name_count(const ZfTajweedReference *r) { return r && r->all ? r->n_names : 0; }

const char *zf_tajweed_reference_name(const ZfTajweedReference *r, int id) {
  if (!r || !r->all || id < 1 || id > r->n_names) return NULL;
  return r->names[id];
}

/* ---- the record of an ayah (the SDKs' words() and crossAyah(), as canonical JSON) ---- */

typedef struct {
  char *buf;
  size_t cap, len; /* len counts every byte, also those past cap */
} Json;

static void j_raw(Json *j, const char *s, size_t n) {
  if (j->len < j->cap) {
    const size_t room = j->cap - j->len, k = n < room ? n : room;
    memcpy(j->buf + j->len, s, k); /* bounded: k <= room */
  }
  j->len += n;
}
static void j_s(Json *j, const char *s) { j_raw(j, s, strlen(s)); }
static void j_int(Json *j, long v) {
  char t[24];
  const int n = snprintf(t, sizeof t, "%ld", v);
  if (n > 0) j_raw(j, t, (size_t)n);
}
static void j_bool(Json *j, int v) { j_s(j, v ? "true" : "false"); }
static void j_str(Json *j, const char *s) { /* names hold no quote, backslash or control byte (take_names) */
  j_s(j, "\"");
  j_s(j, s);
  j_s(j, "\"");
}
/* the counts of a mask, ascending */
static void j_counts(Json *j, unsigned mask) {
  j_s(j, "[");
  int first = 1;
  for (int c = 0; c < 8; ++c)
    if (mask >> c & 1) {
      if (!first) j_s(j, ",");
      j_int(j, c);
      first = 0;
    }
  j_s(j, "]");
}

static const char *const kModes[4] = {"plain", "sukun", "rawm", "ishmam"};
static const char *const kMaddClass[6] = {"", "fixed2", "muttasil", "free", "lazim", "consonant_length"};

static void j_form(Json *j, const ZfTajweedReference *r, const ZfTajweedReferenceForm *x) {
  j_s(j, "{\"start\":");
  j_str(j, x->ibtida ? "ibtida" : "wasl");
  j_s(j, ",\"end\":");
  j_str(j, x->waqf ? "waqf" : "wasl");
  j_s(j, ",\"mode\":");
  j_str(j, kModes[x->mode & 3]);
  j_s(j, ",\"crossAyah\":");
  j_bool(j, x->cross_ayah);
  j_s(j, ",\"wajh\":");
  if (x->wajh) j_str(j, r->names[x->wajh]);
  else j_s(j, "null");
  j_s(j, ",\"units\":[");
  for (int i = 0; i < x->n_units; ++i) {
    if (i) j_s(j, ",");
    j_int(j, x->units[i]);
  }
  j_s(j, "]}");
}

static void j_cross(Json *j, const ZfTajweedReference *r, int surah, int ayah, int side) {
  int word = 0, idx[256];
  const int n = zf_tajweed_reference_cross_ayah(r, surah, ayah, side, &word, idx, 256); /* a word has at most 255 */
  j_s(j, "[");
  for (int i = 0; i < n; ++i) {
    ZfTajweedReferenceForm x;
    zf_tajweed_reference_form(r, surah, ayah, word, idx[i], &x);
    if (i) j_s(j, ",");
    j_form(j, r, &x);
  }
  j_s(j, "]");
}

long zf_tajweed_reference_ayah_json(const ZfTajweedReference *r, int surah, int ayah, char *buf, size_t cap) {
  const int a = ayah_all(r, surah, ayah);
  if (a < 0) return a;
  if (cap && !buf) return -1;
  Json j = {buf, cap, 0};
  const int first = r->a_off[a], count = r->a_count[a], nw = r->a_words[a];
  const int *unit = r->unit + first;
  const uint16_t *flags = r->flags + first;
  j_s(&j, "{\"surah\":");
  j_int(&j, surah);
  j_s(&j, ",\"ayah\":");
  j_int(&j, ayah);
  j_s(&j, ",\"words\":[");
  int at = 0;
  for (int w = 0; w < nw; ++w) {
    /* the word's units: from `at` to the next bar or the ayah's end (take_all checked the shape) */
    int end = at;
    while (end < count && unit[end] != ZFX_BAR) ++end;
    if (w) j_s(&j, ",");
    j_s(&j, "{\"index\":");
    j_int(&j, w);
    j_s(&j, ",\"offset\":");
    j_int(&j, at);
    j_s(&j, ",\"units\":[");
    for (int i = at; i < end; ++i) {
      if (i > at) j_s(&j, ",");
      j_int(&j, unit[i]);
    }
    j_s(&j, "],\"flags\":[");
    for (int i = at; i < end; ++i) {
      const unsigned f = flags[i];
      if (i > at) j_s(&j, ",");
      j_s(&j, "{\"geminate\":");
      j_bool(&j, f & ZF_TAJWEED_UNIT_GEMINATE);
      j_s(&j, ",\"qalqalahSite\":");
      j_bool(&j, f & ZF_TAJWEED_UNIT_QALQALAH_SITE);
      j_s(&j, ",\"qalqalah\":");
      j_int(&j, ZF_TAJWEED_UNIT_QALQALAH(f));
      j_s(&j, ",\"ghunna\":");
      j_int(&j, ZF_TAJWEED_UNIT_GHUNNA(f));
      j_s(&j, ",\"tafkheem\":");
      j_int(&j, ZF_TAJWEED_UNIT_TAFKHEEM(f));
      j_s(&j, "}");
    }
    j_s(&j, "],\"madd\":[");
    int n_m = 0;
    for (int i = 0; i < r->a_n_madd[a]; ++i) {
      ZfTajweedReferenceMadd m;
      madd_at(r, a, i, &m);
      if (m.unit < at || m.unit >= end) continue;
      if (n_m++) j_s(&j, ",");
      j_s(&j, "{\"unit\":");
      j_int(&j, m.unit - at);
      j_s(&j, ",\"maddClass\":");
      j_str(&j, kMaddClass[m.cls]);
      j_s(&j, ",\"kind\":");
      j_str(&j, m.kind ? "free" : "fixed");
      j_s(&j, ",\"allowed\":");
      j_counts(&j, m.allowed);
      j_s(&j, ",\"accepted\":");
      j_counts(&j, m.accepted);
      j_s(&j, ",\"canonical\":");
      j_int(&j, m.canonical);
      j_s(&j, ",\"maddLetter\":");
      j_bool(&j, m.madd_letter);
      j_s(&j, "}");
    }
    int stop = 0;
    const int nf = zf_tajweed_reference_word_forms(r, surah, ayah, w, &stop);
    j_s(&j, "],\"forms\":[");
    for (int i = 0; i < nf; ++i) {
      ZfTajweedReferenceForm x;
      zf_tajweed_reference_form(r, surah, ayah, w, i, &x);
      if (i) j_s(&j, ",");
      j_form(&j, r, &x);
    }
    j_s(&j, "],\"stoppableAfter\":");
    j_bool(&j, stop);
    j_s(&j, "}");
    at = end + 1; /* past the bar */
  }
  j_s(&j, "],\"crossAyah\":{\"previous\":");
  j_cross(&j, r, surah, ayah, 0);
  j_s(&j, ",\"next\":");
  j_cross(&j, r, surah, ayah, 1);
  j_s(&j, "}}");
  if (cap) buf[j.len < cap ? j.len : cap - 1] = 0;
  return (long)j.len;
}
