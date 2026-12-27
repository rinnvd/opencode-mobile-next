package io.github.eslamasabry.oc.engine.integrations.catalog

import io.github.eslamasabry.oc.core.common.Outcome
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** What the provider-model settings writer reported (its exit status is the whole protocol). */
public enum class ProviderModelsWrite(public val code: Int) {
    Saved(code = 0),
    NotSetUp(code = 20),
    Unreadable(code = 21),
    Unsafe(code = 22),
    Busy(code = 23),
    /** The provider entry or its model list does not match the snapshot this restore expects. */
    Changed(code = 24),
    /** A hand-kept `opencode.jsonc` sits beside the file; the app leaves hand-kept settings alone. */
    HandManaged(code = 25),
    Failed(code = 26),
    /** The file holds no provider entry under this id. */
    NoEntry(code = 27),
    ;

    public companion object {
        public fun ofExitCode(code: Int): ProviderModelsWrite =
            entries.firstOrNull { it.code == code } ?: Failed
    }
}

/** The port to this phone's settings file for `providers.<id>.models`. */
public interface ProviderModelsHost {
    /** Stdout is one compact JSON line; the host caps and never logs it. */
    public suspend fun readModels(id: String): Outcome<Pair<Int, String>>

    public suspend fun setModels(input: String): Outcome<Int>

    public suspend fun restoreModels(input: String): Outcome<Int>

    public suspend fun restart(): Outcome<Unit>
}

/** The prior `providers.<id>` shape read back from the settings file before the app replaced its models. */
public data class PriorModelsRead(
    val exists: Boolean,
    val hasModels: Boolean,
    val modelsJson: String?,
)

/** Parses the read step's JSON line; malformed output refuses rather than guessing. */
public fun parsePriorModelsRead(line: String): PriorModelsRead? {
    val obj =
        try {
            Json.parseToJsonElement(line) as? kotlinx.serialization.json.JsonObject
        } catch (_: Exception) {
            null
        } ?: return null
    val exists = (obj["exists"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toBooleanStrictOrNull() } ?: return null
    val hasModels = (obj["hasModels"] as? JsonPrimitive)?.let { if (it.isString) null else it.content.toBooleanStrictOrNull() } ?: return null
    val models = obj["models"]?.takeUnless { it is JsonNull }?.toString()
    return PriorModelsRead(exists, hasModels, models)
}

/**
 * Comment-preserving writer for `providers.<providerId>.models` in this phone's OpenCode 2 settings file,
 * guarded exactly like [OpenRouterRegistrationScript] (same folder, locks, symlink/owner checks, 1 MiB cap,
 * `opencode.jsonc` refusal, temp/fsync/atomic replace and re-read before replace). It patches only the
 * `models` member; every other field, comment and byte stays.
 */
public object ProviderModelsScript {
    public fun readInput(id: String): String =
        buildJsonObject {
                put("op", "read")
                put("id", id)
            }
            .toString()

    public fun setInput(id: String, models: List<String>): String =
        buildJsonObject {
                put("op", "set")
                put("id", id)
                put("models", kotlinx.serialization.json.JsonArray(models.map { JsonPrimitive(it) }))
            }
            .toString()

    public fun restoreInput(
        id: String,
        expect: List<String>,
        existed: Boolean,
        hadModels: Boolean,
        modelsJson: String?,
    ): String =
        buildJsonObject {
                put("op", "restore")
                put("id", id)
                put("expect", kotlinx.serialization.json.JsonArray(expect.map { JsonPrimitive(it) }))
                put("existed", existed)
                put("hadModels", hadModels)
                if (hadModels && modelsJson != null) put("models", Json.parseToJsonElement(modelsJson))
                else put("models", JsonNull)
            }
            .toString()

    public fun script(): String =
        "set -eu\n" +
            "umask 077\n" +
            "# Python is a system executable, never a provider- or agent-owned runtime. The request arrives on stdin.\n" +
            "[ -x /usr/bin/python3 ] || exit 20\n" +
            "exec /usr/bin/python3 -I -c '" +
            PROGRAM +
            "' '" +
            CustomProviderScript.CONFIG_DIR +
            "' '" +
            CustomProviderScript.CARDS_DIR +
            "' 0 2>/dev/null\n"

    public const val PROGRAM: String =
        """import os, sys, json, stat, pathlib, tempfile, fcntl, re, copy
class Stop(Exception):
    def __init__(self, code): self.code = code
def fail(code): raise Stop(code)
LIMIT = 1048576
OWNER = 0
DEPTH = 64
PROVIDER = re.compile(r"[a-z0-9][a-z0-9._-]{0,63}")
SCALAR = re.compile(r"-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][-+]?[0-9]+)?|true|false|null")
def valid_model(value):
    if not isinstance(value, str) or not (1 <= len(value) <= 128) or value == "#": return False
    for c in value:
        code = ord(c)
        if code <= 32 or c == "#" or 0x7f <= code <= 0x9f: return False
    return True
def valid_models(values, least):
    if not isinstance(values, list) or not (least <= len(values) <= 1024): return False
    seen = set()
    for value in values:
        if not valid_model(value) or value in seen: return False
        seen.add(value)
    return True
class Node:
    def __init__(self, value):
        self.start, self.end = 0, 0
        self.value, self.members, self.spans, self.close = value, None, None, None
        self.last_key, self.last_end, self.comma = None, None, None
class Doc:
    def __init__(self, text): self.text, self.at = text, 0
    def blank(self):
        text = self.text
        while self.at < len(text):
            if text[self.at] in " \t\r\n": self.at += 1
            elif text.startswith("//", self.at):
                end = text.find("\n", self.at)
                self.at = len(text) if end < 0 else end
            elif text.startswith("/*", self.at):
                end = text.find("*/", self.at + 2)
                if end < 0: fail(21)
                self.at = end + 2
            else: return
    def peek(self):
        self.blank()
        if self.at >= len(self.text): fail(21)
        return self.text[self.at]
    def value(self, depth):
        if depth > DEPTH: fail(21)
        head = self.peek()
        start = self.at
        if head == "{": node = self.object(depth)
        elif head == "[": node = self.array(depth)
        elif head == "\"": node = Node(self.string())
        else:
            found = SCALAR.match(self.text, self.at)
            if not found: fail(21)
            self.at = found.end()
            node = Node(json.loads(found.group(0)))
        node.start, node.end = start, self.at
        return node
    def string(self):
        text, start = self.text, self.at
        at = start + 1
        while at < len(text) and text[at] != "\"":
            at += 2 if text[at] == "\\" else 1
        if at >= len(text): fail(21)
        self.at = at + 1
        try: return json.loads(text[start:self.at])
        except ValueError: fail(21)
    def object(self, depth):
        node = Node({})
        node.members, node.spans = {}, {}
        self.at += 1
        while self.peek() != "}":
            if self.peek() != "\"": fail(21)
            key_at = self.at
            key = self.string()
            if key in node.members: fail(21)
            if self.peek() != ":": fail(21)
            self.at += 1
            child = self.value(depth + 1)
            node.members[key], node.value[key] = child, child.value
            node.spans[key] = (key_at, child.start, child.end)
            node.last_key, node.last_end, node.comma = key_at, self.at, None
            if self.peek() == ",":
                node.comma = self.at
                self.at += 1
            elif self.peek() != "}": fail(21)
        node.close = self.at
        self.at += 1
        return node
    def array(self, depth):
        node = Node([])
        self.at += 1
        while self.peek() != "]":
            node.value.append(self.value(depth + 1).value)
            if self.peek() == ",": self.at += 1
            elif self.peek() != "]": fail(21)
        self.at += 1
        return node
def parsed(text):
    doc = Doc(text)
    root = doc.value(0)
    doc.blank()
    if doc.at != len(text) or root.members is None: fail(21)
    return root
def dump(value):
    return json.dumps(value, separators=(", ", ": "))
def inserted(text, node, key, value):
    entry = json.dumps(key) + ": " + dump(value)
    if node.last_key is None: return text[:node.close] + entry + text[node.close:]
    line = text.rfind("\n", 0, node.last_key) + 1
    indent = text[line:node.last_key]
    gap = " " if indent.strip() else "\n" + indent
    if node.comma is not None:
        at = node.comma + 1
        return text[:at] + gap + entry + "," + text[at:]
    return text[:node.last_end] + "," + gap + entry + text[node.last_end:]
def replace_member(text, node, key, value):
    key_at, start, end = node.spans[key]
    return text[:start] + dump(value) + text[end:]
def remove_member(text, node, key):
    key_at, start, end = node.spans[key]
    after = end
    while after < len(text) and text[after] in " \t\r\n": after += 1
    if after < len(text) and text[after] == ",":
        after += 1
        while after < len(text) and text[after] in " \t\r\n": after += 1
        return text[:key_at] + text[after:]
    before = key_at
    while before > 0 and text[before - 1] in " \t\r\n": before -= 1
    if before > 0 and text[before - 1] == ",":
        return text[:before - 1] + text[end:]
    return text[:key_at] + text[end:]
def checked(path, folder):
    path = pathlib.Path(path)
    for part in [*reversed(path.parents), path]:
        try: info = os.lstat(part)
        except FileNotFoundError: return False
        if stat.S_ISLNK(info.st_mode) or info.st_uid != OWNER or info.st_mode & 0o022: fail(22)
        if part != path or folder:
            if not stat.S_ISDIR(info.st_mode): fail(22)
        elif not stat.S_ISREG(info.st_mode): fail(22)
    return True
def hold(path):
    checked(path, False)
    try: handle = os.open(path, os.O_CREAT | os.O_RDWR | os.O_NOFOLLOW, 0o600)
    except OSError: fail(22)
    try: fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
    except OSError: fail(23)
    return handle
def read(path):
    if not checked(path, False): return None, None
    try: handle = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    except FileNotFoundError: return None, None
    except OSError: fail(22)
    with os.fdopen(handle, "rb") as stream:
        info = os.fstat(stream.fileno())
        if not stat.S_ISREG(info.st_mode): fail(22)
        raw = stream.read(LIMIT + 1)
    if len(raw) > LIMIT: fail(21)
    return raw, info
def same(path, raw, info):
    try: handle = os.open(path, os.O_RDONLY | os.O_NOFOLLOW)
    except FileNotFoundError: return raw is None
    except OSError: return False
    with os.fdopen(handle, "rb") as stream:
        now = os.fstat(stream.fileno())
        if raw is None or not stat.S_ISREG(now.st_mode): return False
        mark = lambda found: (found.st_dev, found.st_ino, found.st_size, found.st_mtime_ns)
        if mark(now) != mark(info): return False
        return stream.read(LIMIT + 1) == raw
def replace(folder, path, data, mode, raw, info):
    handle, temporary = tempfile.mkstemp(prefix=".oc-models-", dir=folder)
    try:
        with os.fdopen(handle, "wb") as stream:
            os.fchmod(stream.fileno(), mode)
            stream.write(data)
            stream.flush()
            os.fsync(stream.fileno())
        if not same(path, raw, info): fail(24)
        os.replace(temporary, path)
    finally:
        if os.path.lexists(temporary): os.unlink(temporary)
    try:
        directory = os.open(folder, os.O_RDONLY)
        try: os.fsync(directory)
        finally: os.close(directory)
    except OSError: pass
def load_text(folder):
    folder_ok = checked(folder, True)
    if not folder_ok: fail(20)
    if os.path.lexists(folder + "/opencode.jsonc"): fail(25)
    path = folder + "/opencode.json"
    raw, info = read(path)
    if raw is None or not raw.strip(): return "", None, info
    try: text = raw.decode("utf-8")
    except UnicodeDecodeError: fail(21)
    return text, raw, info
def provider_obj(root):
    if "providers" not in root.members: return None, None
    providers = root.members["providers"]
    if providers.members is None: fail(21)
    return providers, providers
def set_models(folder, cards, payload):
    if set(payload) != {"op", "id", "models"}: fail(26)
    identity, models = payload.get("id"), payload.get("models")
    if not isinstance(identity, str) or not PROVIDER.fullmatch(identity): fail(26)
    if not valid_models(models, 1): fail(26)
    models_obj = {model: {} for model in models}
    text, raw, info = load_text(folder)
    if not text.strip(): text = "{}"
    root = parsed(text)
    original = copy.deepcopy(root.value)
    providers, _ = provider_obj(root)
    if providers is None:
        result = inserted(text, root, "providers", {identity: {"models": models_obj}})
    elif identity not in providers.members:
        result = inserted(text, providers, identity, {"models": models_obj})
    else:
        entry = providers.members[identity]
        if entry.members is None: fail(21)
        if "models" in entry.members:
            if entry.members["models"].members is None: fail(21)
            result = replace_member(text, entry, "models", models_obj)
        else:
            result = inserted(text, entry, "models", models_obj)
        root = parsed(result)
    expected = original
    expected.setdefault("providers", {})
    if not isinstance(expected["providers"], dict): fail(21)
    expected["providers"].setdefault(identity, {})
    if not isinstance(expected["providers"][identity], dict): fail(21)
    expected["providers"][identity]["models"] = models_obj
    if parsed(result).value != expected: fail(26)
    data = (result + ("" if result.endswith("\n") else "\n")).encode("utf-8")
    if len(data) > LIMIT: fail(21)
    mode = 0o600 if info is None else stat.S_IMODE(info.st_mode)
    try: replace(folder, folder + "/opencode.json", data, mode, raw, info)
    except Stop: raise
    except Exception: fail(26)
    return 0
def model_keys_equal(node, expect):
    if node.members is None: return False
    keys = list(node.members.keys())
    return len(keys) == len(expect) and set(keys) == set(expect)
def restore_models(folder, cards, payload):
    if set(payload) != {"op", "id", "expect", "existed", "hadModels", "models"}: fail(26)
    identity = payload.get("id")
    expect = payload.get("expect")
    existed = payload.get("existed")
    had = payload.get("hadModels")
    prior = payload.get("models")
    if not isinstance(identity, str) or not PROVIDER.fullmatch(identity): fail(26)
    if not valid_models(expect, 0): fail(26)
    if not isinstance(existed, bool) or not isinstance(had, bool): fail(26)
    if had:
        if not isinstance(prior, dict): fail(26)
    elif prior is not None: fail(26)
    text, raw, info = load_text(folder)
    if not text.strip():
        if existed: fail(27)
        return 0
    root = parsed(text)
    original = copy.deepcopy(root.value)
    providers, _ = provider_obj(root)
    entry = providers.members.get(identity) if providers is not None else None
    if not existed:
        if entry is None:
            expected = original
        else:
            if entry.members is None: fail(24)
            if "models" not in entry.members or not model_keys_equal(entry.members["models"], expect): fail(24)
            if len(entry.members) != 1: fail(24)
            result = remove_member(text, providers, identity)
            expected = original
            expected["providers"].pop(identity, None)
            if parsed(result).value != expected: fail(26)
    else:
        if entry is None: fail(27)
        if entry.members is None: fail(24)
        if "models" not in entry.members or not model_keys_equal(entry.members["models"], expect): fail(24)
        expected = original
        if had:
            result = replace_member(text, entry, "models", prior)
            expected["providers"][identity]["models"] = prior
        else:
            result = remove_member(text, entry, "models")
            expected["providers"][identity].pop("models", None)
        if parsed(result).value != expected: fail(26)
    data = (result + ("" if result.endswith("\n") else "\n")).encode("utf-8")
    if len(data) > LIMIT: fail(21)
    mode = 0o600 if info is None else stat.S_IMODE(info.st_mode)
    try: replace(folder, folder + "/opencode.json", data, mode, raw, info)
    except Stop: raise
    except Exception: fail(26)
    return 0
def read_models(folder, payload):
    if set(payload) != {"op", "id"}: fail(26)
    identity = payload.get("id")
    if not isinstance(identity, str) or not PROVIDER.fullmatch(identity): fail(26)
    text, raw, info = load_text(folder)
    if not text.strip():
        sys.stdout.write("{\"exists\":false,\"hasModels\":false}\n")
        return 0
    root = parsed(text)
    providers = root.value.get("providers", {})
    if not isinstance(providers, dict): fail(21)
    entry = providers.get(identity)
    if not isinstance(entry, dict):
        sys.stdout.write("{\"exists\":false,\"hasModels\":false}\n")
        return 0
    models = entry.get("models")
    if "models" in entry and not isinstance(models, dict): fail(21)
    line = {"exists": True, "hasModels": "models" in entry, "models": models if "models" in entry else None}
    sys.stdout.write(json.dumps(line, separators=(",", ":")) + "\n")
    return 0
def main():
    global OWNER
    folder, cards, OWNER = sys.argv[1], sys.argv[2], int(sys.argv[3])
    if os.getuid() != OWNER: fail(22)
    raw = sys.stdin.buffer.read(262145)
    if len(raw) > 262144: fail(26)
    try: payload = json.loads(raw)
    except ValueError: fail(26)
    if not isinstance(payload, dict): fail(26)
    op = payload.get("op")
    if op == "read": return read_models(folder, payload)
    if not checked(folder, True): fail(20)
    locks = [hold(folder + "/.oc-provider.lock")]
    if checked(cards, True): locks.append(hold(cards + "/lock"))
    if op == "set": return set_models(folder, cards, payload)
    if op == "restore": return restore_models(folder, cards, payload)
    fail(26)
try: code = main()
except Stop as stop: code = stop.code
except Exception: code = 26
sys.exit(code)
"""
}
