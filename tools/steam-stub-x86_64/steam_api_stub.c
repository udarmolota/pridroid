/*
 * libsteam_api.so for the Steam build of Prison Architect under box64: an x86_64 Linux library
 * that plays the Steam client, so the game starts without one. The Steam build quits when
 * SteamAPI_Init() fails ("[SteamWrapper] Failed to launch game through Steam."), and there is no
 * Steam client on the phone. The game itself comes from the player's own Steam licence (the depot
 * is only handed to an account that owns it), so this only stands in for the missing client.
 *
 * The game reaches Steam through versioned C++ interfaces, not the flat C API:
 * SteamInternal_ContextInit() fills a CSteamAPIContext through ISteamClient::GetISteamXxx(...,
 * "SteamUser019") and the like, then calls virtual methods on the objects it got back. So:
 *   - every interface object is { vtable, name }, all sharing one vtable of NSLOTS thunks;
 *   - ISteamClient's methods all answer "the object for this version string": every GetISteamXxx
 *     takes the version string as its last argument, so its slot order does not matter;
 *   - any other method returns 0 ("no", "none", "not logged on"), except the ISteamApps answers
 *     below. With BLoggedOn false the game turns its achievements off by itself.
 *
 * DLC: ISteamApps::BIsDlcInstalled / BIsSubscribedApp answer "yes" only for the app ids the
 * launcher lists in PRIDROID_STEAM_DLC (comma-separated) — the DLC the signed-in account owns.
 * Prison Architect asks for Free For Life (2085570), Future Tech Pack (2184800) and Jungle Pack
 * (2237250); recon on 2026-12-20 saw no other DLC queried through Steam.
 *
 * PRIDROID_STEAM_STUB_TRACE=1 logs the first calls of every (interface, slot) to stderr, which
 * lands in pridroid.log, with "[S_STUB]" — how the slots above were found.
 *
 * Built freestanding (no libc headers for x86_64 glibc here); the few libc calls are declared
 * by hand and bind to the game's glibc at load time. See build.sh.
 */

typedef unsigned long uint64_t;
typedef unsigned int uint32_t;
typedef unsigned long uintptr_t;
typedef unsigned long size_t;

extern int snprintf(char *buf, size_t n, const char *fmt, ...);
extern long write(int fd, const void *buf, size_t n);
extern char *getenv(const char *name);

#define EXPORT __attribute__((visibility("default")))
#define NSLOTS 256
#define MAX_OBJECTS 48
#define LOG_PER_SLOT 3
#define MAX_DLC 64

static int g_trace;                 /* PRIDROID_STEAM_STUB_TRACE=1 */
static uint32_t g_dlc[MAX_DLC];     /* PRIDROID_STEAM_DLC */
static int g_ndlc;

static void stub_log(const char *line) {
    size_t n = 0;
    while (line[n]) n++;
    write(2, line, n);
}

/* ---------------------------------------------------------------- interface objects */

struct iface {
    void **vtbl;          /* must stay first: the game calls through it */
    char name[48];        /* interface version string, e.g. "SteamUser019" */
    int is_client;
    unsigned char logged[NSLOTS];
};

static void *g_vtbl[NSLOTS];
static struct iface g_objects[MAX_OBJECTS];
static int g_nobjects;

static int str_eq(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static int starts_ci(const char *s, const char *p) {
    for (; *p; s++, p++) {
        char c = *s, d = *p;
        if (c >= 'a' && c <= 'z') c -= 32;
        if (d >= 'a' && d <= 'z') d -= 32;
        if (c != d) return 0;
    }
    return 1;
}

/* A plausible pointer to an interface version string ("SteamXxx" / "STEAMXXX_INTERFACE_..."). */
static const char *as_version(uint64_t v) {
    if (v < 0x10000) return 0;              /* HSteamUser / HSteamPipe are small integers */
    const char *s = (const char *)(uintptr_t)v;
    return starts_ci(s, "steam") ? s : 0;
}

static struct iface *object_for(const char *version) {
    for (int i = 0; i < g_nobjects; i++)
        if (str_eq(g_objects[i].name, version)) return &g_objects[i];
    if (g_nobjects == MAX_OBJECTS) return &g_objects[MAX_OBJECTS - 1];
    struct iface *o = &g_objects[g_nobjects++];
    o->vtbl = g_vtbl;
    int n = 0;
    while (version[n] && n < (int)sizeof(o->name) - 1) { o->name[n] = version[n]; n++; }
    o->name[n] = 0;
    o->is_client = starts_ci(version, "steamclient");
    if (g_trace) {
        char line[160];
        snprintf(line, sizeof line, "[S_STUB] interface %s -> %p\n", o->name, (void *)o);
        stub_log(line);
    }
    return o;
}

/* ---------------------------------------------------------------- per-method answers */

static int dlc_owned(uint64_t app) {
    for (int i = 0; i < g_ndlc; i++)
        if (g_dlc[i] == (uint32_t)app) return 1;
    return 0;
}

/* ISteamApps008 (STEAMAPPS_INTERFACE_VERSION008), in SDK order. */
enum { APPS_BIsSubscribed = 0, APPS_BIsSubscribedApp = 6, APPS_BIsDlcInstalled = 7 };

static uint64_t apps_answer(int slot, uint64_t a) {
    switch (slot) {
        case APPS_BIsSubscribed:    return 1;             /* the depot came from this licence */
        case APPS_BIsSubscribedApp:
        case APPS_BIsDlcInstalled: {
            int owned = dlc_owned(a);
            char line[96];
            snprintf(line, sizeof line, "[S_STUB] DLC %lu: %s\n", a, owned ? "owned" : "not owned");
            stub_log(line);
            return owned;
        }
    }
    return 0;
}

static uint64_t dispatch(struct iface *self, int slot, uint64_t a, uint64_t b, uint64_t c,
                         uint64_t d, uint64_t e) {
    uint64_t ret = 0;
    if (self->is_client) {
        /* GetISteamXxx(hUser, hPipe, version) or GetISteamUtils(hPipe, version). */
        const char *v = as_version(c);
        if (!v) v = as_version(b);
        if (!v) v = as_version(a);
        ret = v ? (uint64_t)(uintptr_t)object_for(v) : 1;   /* CreateSteamPipe & co: "1" */
    } else if (starts_ci(self->name, "STEAMAPPS_INTERFACE_VERSION")) {
        ret = apps_answer(slot, a);
    }
    if (g_trace && self->logged[slot] < LOG_PER_SLOT) {
        self->logged[slot]++;
        char line[200];
        snprintf(line, sizeof line, "[S_STUB] %s #%d (%#lx, %#lx, %#lx, %#lx, %#lx) = %#lx\n",
                 self->name, slot, a, b, c, d, e, ret);
        stub_log(line);
    }
    return ret;
}

#define THUNK(n) \
    static uint64_t slot_##n(struct iface *self, uint64_t a, uint64_t b, uint64_t c, uint64_t d, \
                             uint64_t e) { return dispatch(self, n, a, b, c, d, e); }
#define FILL(n) g_vtbl[n] = (void *)slot_##n;

/* 256 thunks, named and numbered in hex (slot_0x2a is slot 42); the logs print the slot in decimal. */
#define T4(a,b,c,d) THUNK(a) THUNK(b) THUNK(c) THUNK(d)
#define F4(a,b,c,d) FILL(a) FILL(b) FILL(c) FILL(d)
#define T16(x) T4(x##0,x##1,x##2,x##3) T4(x##4,x##5,x##6,x##7) T4(x##8,x##9,x##a,x##b) T4(x##c,x##d,x##e,x##f)
#define F16(x) F4(x##0,x##1,x##2,x##3) F4(x##4,x##5,x##6,x##7) F4(x##8,x##9,x##a,x##b) F4(x##c,x##d,x##e,x##f)
T16(0x0) T16(0x1) T16(0x2) T16(0x3) T16(0x4) T16(0x5) T16(0x6) T16(0x7)
T16(0x8) T16(0x9) T16(0xa) T16(0xb) T16(0xc) T16(0xd) T16(0xe) T16(0xf)

__attribute__((constructor)) static void stub_init(void) {
    F16(0x0) F16(0x1) F16(0x2) F16(0x3) F16(0x4) F16(0x5) F16(0x6) F16(0x7)
    F16(0x8) F16(0x9) F16(0xa) F16(0xb) F16(0xc) F16(0xd) F16(0xe) F16(0xf)

    const char *t = getenv("PRIDROID_STEAM_STUB_TRACE");
    g_trace = t && t[0] == '1';
    for (const char *s = getenv("PRIDROID_STEAM_DLC"); s && *s && g_ndlc < MAX_DLC; ) {
        uint32_t v = 0;
        int digits = 0;
        while (*s >= '0' && *s <= '9') { v = v * 10 + (uint32_t)(*s++ - '0'); digits++; }
        if (digits) g_dlc[g_ndlc++] = v;
        if (*s) s++;                       /* skip the separator */
    }

    char line[96];
    snprintf(line, sizeof line, "[S_STUB] PriDroid steam_api stub loaded: %d DLC listed%s\n",
             g_ndlc, g_trace ? ", tracing" : "");
    stub_log(line);
}

/* ---------------------------------------------------------------- flat entry points */

static void log_call(const char *what) {
    if (!g_trace) return;
    char line[160];
    snprintf(line, sizeof line, "[S_STUB] %s\n", what);
    stub_log(line);
}

EXPORT int SteamAPI_Init(void) { log_call("SteamAPI_Init -> true"); return 1; }
EXPORT int SteamAPI_InitSafe(void) { log_call("SteamAPI_InitSafe -> true"); return 1; }
EXPORT int SteamAPI_IsSteamRunning(void) { return 1; }
EXPORT int SteamAPI_RestartAppIfNecessary(uint32_t app) { (void)app; return 0; }
EXPORT void SteamAPI_Shutdown(void) { log_call("SteamAPI_Shutdown"); }
EXPORT void SteamAPI_RunCallbacks(void) {}
EXPORT void SteamAPI_RegisterCallback(void *cb, int id) { (void)cb; (void)id; }
EXPORT void SteamAPI_UnregisterCallback(void *cb) { (void)cb; }
EXPORT void SteamAPI_RegisterCallResult(void *cb, uint64_t call) { (void)cb; (void)call; }
EXPORT void SteamAPI_UnregisterCallResult(void *cb, uint64_t call) { (void)cb; (void)call; }
EXPORT int SteamAPI_GetHSteamPipe(void) { return 1; }
EXPORT int SteamAPI_GetHSteamUser(void) { return 1; }

EXPORT void *SteamInternal_CreateInterface(const char *version) {
    if (g_trace) {
        char line[160];
        snprintf(line, sizeof line, "[S_STUB] CreateInterface(%s)\n", version ? version : "(null)");
        stub_log(line);
    }
    return version ? object_for(version) : 0;
}

/* The SDK's per-module context: { void (*init)(void *ctx); uintptr_t counter; ctx... }. The
 * game's init callback fills ctx through ISteamClient; ours runs it once. */
struct context_init_data { void (*init)(void *ctx); uintptr_t counter; char ctx[1]; };

EXPORT void *SteamInternal_ContextInit(void *data) {
    struct context_init_data *p = (struct context_init_data *)data;
    if (p->counter != 1) {
        log_call("ContextInit: filling the game's Steam context");
        p->init(&p->ctx);
        p->counter = 1;
    }
    return &p->ctx;
}
