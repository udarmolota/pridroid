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
 *   - any other method returns 0 ("no", "none") unless answered below.
 *
 * DLC: ISteamApps::BIsDlcInstalled / BIsSubscribedApp answer "yes" only for the app ids the
 * launcher lists in PRIDROID_STEAM_DLC (comma-separated) — the DLC the signed-in account owns
 * minus those switched off for the instance. The game asks for all eleven of its DLC.
 *
 * Achievements and stats: when the launcher names a file in PRIDROID_STEAM_STATS, the user is
 * "logged on" (ISteamUser::BLoggedOn, GetSteamID from PRIDROID_STEAM_ID, ISteamFriends persona from
 * PRIDROID_STEAM_PERSONA) and ISteamUserStats keeps achievements and stats in that file, in
 * ValDroid's format: "stat NAME VALUE BASE" and "ach NAME" lines, BASE = Steam's value at the last
 * sync. RequestCurrentStats answers with UserStatsReceived_t and StoreStats with UserStatsStored_t,
 * through SteamAPI_RunCallbacks, so the game's achievement system starts. Nothing is ever lowered:
 * Clear and Reset are refused. The launcher sends what the phone added to Steam (SteamStatsSync).
 * Without the file the user stays offline and the game turns its achievements off by itself.
 *
 * PRIDROID_STEAM_STUB_TRACE=1 logs the first calls of every (interface, slot) to stderr, which
 * lands in pridroid.log, with "[S_STUB]" — how the slots used here were found.
 *
 * Built freestanding (no libc headers for x86_64 glibc here); the few libc calls are declared
 * by hand and bind to the game's glibc at load time. See build.sh.
 */

typedef unsigned long uint64_t;
typedef unsigned int uint32_t;
typedef int int32_t;
typedef unsigned char uint8_t;
typedef unsigned long uintptr_t;
typedef unsigned long size_t;
typedef struct FILE FILE;

extern int snprintf(char *buf, size_t n, const char *fmt, ...);
extern int sscanf(const char *s, const char *fmt, ...);
extern long write(int fd, const void *buf, size_t n);
extern char *getenv(const char *name);
extern FILE *fopen(const char *path, const char *mode);
extern char *fgets(char *s, int n, FILE *f);
extern int fputs(const char *s, FILE *f);
extern int fclose(FILE *f);
extern int rename(const char *from, const char *to);
extern unsigned long strtoul(const char *s, char **end, int base);

#define EXPORT __attribute__((visibility("default")))
#define NSLOTS 256
#define MAX_OBJECTS 48
#define LOG_PER_SLOT 3
#define MAX_DLC 64
#define APP_ID 233450UL

static int g_trace;                 /* PRIDROID_STEAM_STUB_TRACE=1 */
static uint32_t g_dlc[MAX_DLC];     /* PRIDROID_STEAM_DLC */
static int g_ndlc;
static const char *g_stats_path;    /* PRIDROID_STEAM_STATS; null = offline */
static uint64_t g_steam_id = 76561197960287930UL;   /* a valid individual SteamID until told */
static const char *g_persona = "Player";

static void stub_log(const char *line) {
    size_t n = 0;
    while (line[n]) n++;
    write(2, line, n);
}

static size_t str_len(const char *s) { size_t n = 0; while (s[n]) n++; return n; }

static int str_eq(const char *a, const char *b) {
    while (*a && *a == *b) { a++; b++; }
    return *a == *b;
}

static void str_copy(char *dst, const char *src, size_t cap) {
    size_t i = 0;
    for (; src[i] && i + 1 < cap; i++) dst[i] = src[i];
    dst[i] = 0;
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

/* ---------------------------------------------------------------- callbacks */

/* CCallbackBase: vtable { Run(void *param), Run(void *param, bool ioFailure, SteamAPICall_t),
 * GetCallbackSizeBytes() }. The game registers its handlers with SteamAPI_RegisterCallback and
 * Steam calls Run(param) from SteamAPI_RunCallbacks; queued answers are delivered there. */
#define MAX_CALLBACKS 64
#define MAX_QUEUED 16
struct registered { void *cb; int id; };
static struct registered g_callbacks[MAX_CALLBACKS];
static int g_ncallbacks;
struct queued { int id; int size; uint8_t data[32]; };
static struct queued g_queue[MAX_QUEUED];
static int g_nqueued;

static void post(int id, const void *data, int size) {
    if (g_nqueued == MAX_QUEUED || size > (int)sizeof g_queue[0].data) return;
    struct queued *q = &g_queue[g_nqueued++];
    q->id = id;
    q->size = size;
    for (int i = 0; i < size; i++) q->data[i] = ((const uint8_t *)data)[i];
}

static void put_u64(uint8_t *p, uint64_t v) { for (int i = 0; i < 8; i++) p[i] = (uint8_t)(v >> (8 * i)); }
static void put_u32(uint8_t *p, uint32_t v) { for (int i = 0; i < 4; i++) p[i] = (uint8_t)(v >> (8 * i)); }

/* Linux callback structs are packed to 4 (VALVE_CALLBACK_PACK_SMALL). */
static void post_stats_received(void) {          /* UserStatsReceived_t, 1101 */
    uint8_t d[20];
    put_u64(d, APP_ID);                           /* m_nGameID */
    put_u32(d + 8, 1);                            /* m_eResult = k_EResultOK */
    put_u64(d + 12, g_steam_id);                  /* m_steamIDUser */
    post(1101, d, sizeof d);
}

static void post_stats_stored(void) {            /* UserStatsStored_t, 1102 */
    uint8_t d[12];
    put_u64(d, APP_ID);
    put_u32(d + 8, 1);
    post(1102, d, sizeof d);
}

/* ---------------------------------------------------------------- achievements and stats file */

#define MAX_STATS 128
#define MAX_ACH 128
struct stat_entry { char name[64]; double value, base; };
static struct stat_entry g_stats[MAX_STATS];
static int g_nstats;
static char g_ach[MAX_ACH][64];
static int g_nach;
static int g_stats_loaded;

static void stats_load(void) {
    if (g_stats_loaded || !g_stats_path) return;
    g_stats_loaded = 1;
    FILE *f = fopen(g_stats_path, "r");
    if (!f) return;
    char line[256], name[64];
    double value, base;
    while (fgets(line, sizeof line, f)) {
        if (sscanf(line, "stat %63s %lf %lf", name, &value, &base) == 3 && g_nstats < MAX_STATS) {
            str_copy(g_stats[g_nstats].name, name, sizeof g_stats[0].name);
            g_stats[g_nstats].value = value;
            g_stats[g_nstats].base = base;
            g_nstats++;
        } else if (sscanf(line, "ach %63s", name) == 1 && g_nach < MAX_ACH) {
            str_copy(g_ach[g_nach++], name, sizeof g_ach[0]);
        }
    }
    fclose(f);
}

static void stats_save(void) {
    if (!g_stats_path) return;
    char tmp[512];
    snprintf(tmp, sizeof tmp, "%s.tmp", g_stats_path);
    FILE *f = fopen(tmp, "w");
    if (!f) return;
    char line[160];
    for (int i = 0; i < g_nstats; i++) {
        snprintf(line, sizeof line, "stat %s %.17g %.17g\n", g_stats[i].name, g_stats[i].value, g_stats[i].base);
        fputs(line, f);
    }
    for (int i = 0; i < g_nach; i++) {
        snprintf(line, sizeof line, "ach %s\n", g_ach[i]);
        fputs(line, f);
    }
    fclose(f);
    rename(tmp, g_stats_path);
}

static struct stat_entry *stat_find(const char *name, int create) {
    for (int i = 0; i < g_nstats; i++)
        if (str_eq(g_stats[i].name, name)) return &g_stats[i];
    if (!create || g_nstats == MAX_STATS || str_len(name) >= sizeof g_stats[0].name) return 0;
    struct stat_entry *s = &g_stats[g_nstats++];
    str_copy(s->name, name, sizeof s->name);
    s->value = s->base = 0;
    return s;
}

static int ach_has(const char *name) {
    for (int i = 0; i < g_nach; i++) if (str_eq(g_ach[i], name)) return 1;
    return 0;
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
    str_copy(o->name, version, sizeof o->name);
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

/* ISteamApps008, in SDK order. */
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

/* ISteamUser019, in SDK order. */
enum { USER_BLoggedOn = 1, USER_GetSteamID = 2 };

/* ISteamFriends015: GetPersonaName first. */
enum { FRIENDS_GetPersonaName = 0 };

/* ISteamUserStats011, in SDK order. */
enum {
    STATS_RequestCurrentStats = 0, STATS_GetStatInt = 1, STATS_GetStatFloat = 2,
    STATS_SetStatInt = 3, STATS_SetStatFloat = 4, STATS_UpdateAvgRateStat = 5,
    STATS_GetAchievement = 6, STATS_SetAchievement = 7, STATS_ClearAchievement = 8,
    STATS_GetAchievementAndUnlockTime = 9, STATS_StoreStats = 10, STATS_GetAchievementIcon = 11,
    STATS_GetAchievementDisplayAttribute = 12, STATS_IndicateAchievementProgress = 13,
    STATS_GetNumAchievements = 14, STATS_GetAchievementName = 15, STATS_ResetAllStats = 21
};

static const char *const k_empty = "";

static void log_stat_call(const char *what, const char *name, double v) {
    char line[160];
    snprintf(line, sizeof line, "[S_STUB] stats %s %s %.17g\n", what, name ? name : "?", v);
    stub_log(line);
}

/* a = first argument after `this`, b = second, c = third; f = the first float argument. */
static uint64_t stats_answer(int slot, uint64_t a, uint64_t b, uint64_t c, float f) {
    if (!g_stats_path) return 0;
    stats_load();
    const char *name = (const char *)(uintptr_t)a;
    switch (slot) {
        case STATS_RequestCurrentStats:
            post_stats_received();
            return 1;
        case STATS_GetStatInt: {
            struct stat_entry *s = stat_find(name, 0);
            if (b) *(int32_t *)(uintptr_t)b = s ? (int32_t)s->value : 0;
            return 1;
        }
        case STATS_GetStatFloat: {
            struct stat_entry *s = stat_find(name, 0);
            if (b) *(float *)(uintptr_t)b = s ? (float)s->value : 0.0f;
            return 1;
        }
        case STATS_SetStatInt:
        case STATS_SetStatFloat: {
            double v = slot == STATS_SetStatInt ? (double)(int32_t)b : (double)f;
            struct stat_entry *s = stat_find(name, 1);
            if (!s) return 0;
            if (v != s->value) { s->value = v; if (g_trace) log_stat_call("set", name, v); }
            return 1;
        }
        case STATS_GetAchievement:
            if (b) *(uint8_t *)(uintptr_t)b = (uint8_t)ach_has(name);
            return 1;
        case STATS_GetAchievementAndUnlockTime:
            if (b) *(uint8_t *)(uintptr_t)b = (uint8_t)ach_has(name);
            if (c) *(uint32_t *)(uintptr_t)c = 0;
            return 1;
        case STATS_SetAchievement:
            if (!ach_has(name) && g_nach < MAX_ACH && str_len(name) < sizeof g_ach[0]) {
                str_copy(g_ach[g_nach++], name, sizeof g_ach[0]);
                log_stat_call("achievement unlocked:", name, g_nach);
                stats_save();
            }
            return 1;
        case STATS_ClearAchievement:
        case STATS_ResetAllStats:
            return 0;                             /* refused: nothing is ever lowered here */
        case STATS_StoreStats:
            stats_save();
            post_stats_stored();
            return 1;
        case STATS_GetAchievementDisplayAttribute:
        case STATS_GetAchievementName:
            return (uint64_t)(uintptr_t)k_empty;  /* a string, never NULL */
        case STATS_IndicateAchievementProgress:
            return 1;
    }
    return 0;
}

static uint64_t dispatch(struct iface *self, int slot, uint64_t a, uint64_t b, uint64_t c,
                         uint64_t d, uint64_t e, float f) {
    uint64_t ret = 0;
    if (self->is_client) {
        /* GetISteamXxx(hUser, hPipe, version) or GetISteamUtils(hPipe, version). */
        const char *v = as_version(c);
        if (!v) v = as_version(b);
        if (!v) v = as_version(a);
        ret = v ? (uint64_t)(uintptr_t)object_for(v) : 1;   /* CreateSteamPipe & co: "1" */
    } else if (starts_ci(self->name, "STEAMAPPS_INTERFACE_VERSION")) {
        ret = apps_answer(slot, a);
    } else if (starts_ci(self->name, "SteamUser0")) {
        if (slot == USER_BLoggedOn) ret = g_stats_path ? 1 : 0;
        else if (slot == USER_GetSteamID) ret = g_steam_id;   /* CSteamID comes back in rax */
    } else if (starts_ci(self->name, "SteamFriends0")) {
        if (slot == FRIENDS_GetPersonaName) ret = (uint64_t)(uintptr_t)g_persona;
    } else if (starts_ci(self->name, "STEAMUSERSTATS_INTERFACE_VERSION")) {
        ret = stats_answer(slot, a, b, c, f);
    }
    if (g_trace && self->logged[slot] < LOG_PER_SLOT) {
        self->logged[slot]++;
        char line[256];
        /* For the stats interface the first argument is usually a name: show it. */
        const char *s = "";
        if (starts_ci(self->name, "STEAMUSERSTATS_INTERFACE_VERSION") && slot >= 1 && slot <= 13
                && slot != STATS_StoreStats && a >= 0x10000)
            s = (const char *)(uintptr_t)a;
        snprintf(line, sizeof line, "[S_STUB] %s #%d (%#lx, %#lx, %#lx, %#lx, %#lx, f=%g) \"%.60s\" = %#lx\n",
                 self->name, slot, a, b, c, d, e, (double)f, s, ret);
        stub_log(line);
    }
    return ret;
}

/* Every thunk also takes a float: SysV passes float arguments in xmm0 whatever their position,
 * so SetStat(name, float) arrives as f while the integer arguments stay in a..e. */
#define THUNK(n) \
    static uint64_t slot_##n(struct iface *self, uint64_t a, uint64_t b, uint64_t c, uint64_t d, \
                             uint64_t e, float f) { return dispatch(self, n, a, b, c, d, e, f); }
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
    const char *p = getenv("PRIDROID_STEAM_STATS");
    if (p && *p) g_stats_path = p;
    const char *id = getenv("PRIDROID_STEAM_ID");
    if (id && *id) {
        uint64_t v = strtoul(id, 0, 10);
        if (v) g_steam_id = v;
    }
    const char *persona = getenv("PRIDROID_STEAM_PERSONA");
    if (persona && *persona) g_persona = persona;

    char line[128];
    snprintf(line, sizeof line, "[S_STUB] PriDroid steam_api stub loaded: %d DLC listed, achievements %s%s\n",
             g_ndlc, g_stats_path ? "on" : "off", g_trace ? ", tracing" : "");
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

EXPORT void SteamAPI_RegisterCallback(void *cb, int id) {
    if (g_trace) {
        char line[96];
        snprintf(line, sizeof line, "[S_STUB] RegisterCallback id=%d\n", id);
        stub_log(line);
    }
    if (g_ncallbacks < MAX_CALLBACKS) { g_callbacks[g_ncallbacks].cb = cb; g_callbacks[g_ncallbacks].id = id; g_ncallbacks++; }
}

EXPORT void SteamAPI_UnregisterCallback(void *cb) {
    for (int i = 0; i < g_ncallbacks; i++)
        if (g_callbacks[i].cb == cb) { g_callbacks[i] = g_callbacks[--g_ncallbacks]; i--; }
}

/* Deliver what was queued since the last call: each answer goes to every handler of its id. */
EXPORT void SteamAPI_RunCallbacks(void) {
    if (!g_nqueued) return;
    struct queued now[MAX_QUEUED];
    int n = g_nqueued;
    for (int i = 0; i < n; i++) now[i] = g_queue[i];
    g_nqueued = 0;
    for (int i = 0; i < n; i++) {
        int delivered = 0;
        for (int j = 0; j < g_ncallbacks; j++) {
            if (g_callbacks[j].id != now[i].id) continue;
            void *cb = g_callbacks[j].cb;
            void (*run)(void *, void *) = (void (*)(void *, void *))(*(void ***)cb)[0];
            run(cb, now[i].data);
            delivered++;
        }
        if (g_trace) {
            char line[96];
            snprintf(line, sizeof line, "[S_STUB] callback %d delivered to %d handler(s)\n", now[i].id, delivered);
            stub_log(line);
        }
    }
}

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
