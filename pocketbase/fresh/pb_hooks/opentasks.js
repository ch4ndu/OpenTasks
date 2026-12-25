function check(ok, code = "invalid", status = 400) {
    if (!ok) {
        const error = new Error(code)
        error.reply = { status, code }
        throw error
    }
}

function parse(text) {
    try {
        return JSON.parse(text)
    } catch (_) {
        check(false)
    }
}

function key(id) {
    check(typeof id === "string" && id.length <= 1500 && /^[a-zA-Z0-9_:-][a-zA-Z0-9_.:-]*$/.test(id) &&
        !(id.startsWith("__") && id.endsWith("__")))
    return id
}

function metadataKey(id) {
    check(typeof id === "string" && id.length > 0 && id.length <= 1500 && id === id.trim() &&
        id !== "." && id !== ".." && !/[/\\\x00-\x1f]/.test(id))
    return id
}

function decimal(value) {
    check(typeof value === "string" && /^(0|[1-9]\d*)$/.test(value) && Number.isSafeInteger(Number(value)))
    return Number(value)
}

function collectionName(value) {
    check(typeof value === "string" && Object.prototype.hasOwnProperty.call(fields, value))
    return value
}

function capabilities(app) {
    const meta = app.findFirstRecordByFilter("ot_meta", "protocol = {:p}", { p: 1 })
    const instance = meta.getString("instance")
    check(instance.length === 32, "incompatible", 503)
    return { target: "0.40.6", protocol: 1, instance }
}

function handle(e, files) {
    let result, failure, q, upload
    try {
        const body = e.requestInfo().body
        // Convert Go maps and slices to ordinary JS objects before validating or mapping arrays.
        q = parse(typeof body.request === "string" ? body.request : JSON.stringify(body))
        check(q && typeof q.action === "string")
        check(q.userId === e.auth.id, "owner", 403)
        if (q.importId === undefined) q.importId = ""
        if (q.importId !== "") metadataKey(q.importId)
        if (q.action === "upload") upload = files.prepare(e, q, check)
    } catch (error) {
        const reply = error.reply || { status: 400, code: "invalid" }
        return e.json(reply.status, { error: reply.code })
    }

    try {
        $app.runInTransaction((tx) => {
            try {
                check(q.instance === capabilities(tx).instance, "instance", 409)
                const c = context(tx, e.auth.id, q.importId)
                if (q.minSequence !== undefined) check(c.sequence() >= decimal(q.minSequence), "rollback", 409)
                const data = dispatch(c, q, files, upload)
                result = { instance: q.instance, userId: c.owner, sequence: String(c.sequence()), ...data }
            } catch (error) {
                // Preserve only protocol failures across the Go transaction boundary.
                failure = error.reply
                throw error
            }
        })
    } catch (_) {
        return failure ? e.json(failure.status, { error: failure.code }) : e.json(500, { error: "internal" })
    }
    if (q.action === "download") return files.send(e, result)
    return e.json(200, result)
}

// All reads, including absence checks, use the transaction app and the authenticated owner.
function context(tx, owner, importId) {
    function find(table, where = "", params = {}) {
        const filter = where ? "owner = {:owner} && " + where : "owner = {:owner}"
        return tx.findRecordsByFilter(table, filter, "", 1, 0, { ...params, owner })[0]
    }
    function create(table) {
        const row = new Record(tx.findCollectionByNameOrId(table))
        row.set("owner", owner)
        return row
    }
    function record(collection, id) {
        return find("ot_records", "bucket = {:bucket} && localId = {:id}", { bucket: collectionName(collection), id: key(id) })
    }
    function observed(collection, id, revision) {
        const row = record(collection, id)
        check((row ? row.getInt("revision") : 0) === decimal(revision), "stale", 409)
        return row
    }

    const account = find("ot_accounts") || create("ot_accounts")
    const phase = account.getString("phase") || "empty"
    const sequence = () => account.getInt("sequence")
    function advance() {
        const next = Math.max(Date.now(), sequence() + 1)
        check(Number.isSafeInteger(next), "overflow", 500)
        if (!account.getString("phase")) account.set("phase", "ready")
        account.set("sequence", next)
        tx.save(account)
        return next
    }
    return { tx, owner, importId, find, create, record, observed, account, phase, sequence, advance, check, key }
}

function namespace(c, q) {
    const { account, phase, importId } = c
    const matches = importId !== "" && importId === account.getString("importId")
    if (q.action !== "state") {
        metadataKey(importId)
        check(typeof q.digest === "string" && q.digest.trim() && q.digest.length <= 1500)
        if (q.action === "reserve" && phase === "empty") {
            for (const table of ["ot_records", "ot_images", "ot_operations"]) {
                check(!c.find(table), "occupied", 409)
            }
            account.set("phase", "importing")
            account.set("importId", importId)
            account.set("digest", q.digest)
            c.advance()
        } else {
            check(matches && q.digest === account.getString("digest"), "occupied", 409)
            if (q.action === "ready" && phase === "importing") {
                // Freeze the exact snapshot the importing client just verified.
                check(decimal(q.expectedSequence) === c.sequence(), "stale", 409)
                account.set("phase", "ready")
                c.advance()
            }
        }
    }
    const visible = matches || q.action !== "state"
    return {
        phase: account.getString("phase") || "empty",
        importId: visible ? account.getString("importId") : "",
        digest: visible ? account.getString("digest") : "",
    }
}

function dispatch(c, q, files, upload) {
    if (["state", "reserve", "ready"].includes(q.action)) return namespace(c, q)
    if (c.phase === "importing" || c.importId) {
        check(c.importId && c.importId === c.account.getString("importId"), "reserved", 409)
    }
    switch (q.action) {
        case "get": return { record: wire(c.record(q.collection, q.id)) }
        case "page": return page(c, q)
        case "write": return write(c, q, files)
        case "operation": {
            const row = operation(c, q.operationId)
            return { receipt: row ? parse(row.getString("receipt")) : null }
        }
        case "upload":
        case "image":
        case "download":
        case "deleteImage":
            return files.handle(c, q, upload)
        default: check(false)
    }
}

function wire(row) {
    if (!row) return null
    return {
        collection: row.getString("bucket"), id: row.getString("localId"), payload: row.getString("payload"),
        revision: String(row.getInt("revision")), changedAt: String(row.getInt("changedAt")),
        operationId: row.getString("operationId"), importId: row.getString("importId"),
    }
}

function page(c, q) {
    check(Number.isInteger(q.limit) && q.limit >= 1 && q.limit <= 100)
    const params = { owner: c.owner, bucket: collectionName(q.collection), time: decimal(q.changedAt) }
    check(params.time <= c.sequence(), "rollback", 409)
    let cursor = "changedAt >= {:time}"
    if (q.afterId !== undefined && q.afterId !== "") {
        params.after = key(q.afterId)
        cursor = "(changedAt > {:time} || (changedAt = {:time} && localId > {:after}))"
    }
    const rows = c.tx.findRecordsByFilter("ot_records", "owner = {:owner} && bucket = {:bucket} && " + cursor,
        "changedAt,localId", q.limit + 1, 0, params)
    return { records: Array.from(rows).slice(0, q.limit).map(wire), hasMore: rows.length > q.limit }
}

function operation(c, id) {
    return c.find("ot_operations", "operationId = {:op}", { op: metadataKey(id) })
}

function write(c, q, files) {
    check(Array.isArray(q.checks) && Array.isArray(q.writes) && q.writes.length >= 1 && q.writes.length <= 2)
    check(q.checks.length >= q.writes.length && q.checks.length <= 16)
    function entry(v, field) {
        check(v && Object.keys(v).length === 3 && typeof v[field] === "string")
        return [collectionName(v.collection), key(v.id), v[field]]
    }
    const fingerprint = $security.sha256(JSON.stringify([
        c.importId, q.checks.map(v => entry(v, "revision")), q.writes.map(v => entry(v, "payload")),
    ]))
    const prior = operation(c, q.operationId)
    if (prior) {
        check(prior.getString("fingerprint") === fingerprint, "operationMismatch", 409)
        return { receipt: parse(prior.getString("receipt")) }
    }
    check(!c.importId || c.phase === "importing", "closed", 409)

    const checked = new Map()
    for (const v of q.checks) {
        const name = v.collection + "/" + v.id
        check(!checked.has(name))
        checked.set(name, c.observed(v.collection, v.id, v.revision))
    }
    function observed(collection, id) {
        const name = collection + "/" + id
        check(checked.has(name))
        return checked.get(name)
    }
    const edits = q.writes.map(v => {
        const row = observed(v.collection, v.id)
        const value = payload(v)
        const old = row ? decoded(row.getString("payload"), v.collection) : null
        check(!row || !c.importId, "occupied", 409)
        if (old && old.isDeleted) {
            check(!["tasks", "attachments", "habits", "habit_checks"].includes(v.collection), "deleted", 409)
            if (!value.isDeleted && v.collection !== "task_tags") {
                check(["categories", "tags", "notes", "countdowns"].includes(v.collection), "deleted", 409)
                check(compareTime(value.updatedAt, old.updatedAt) > 0, "stale", 409)
            }
        }
        if (old && v.collection === "habit_checks") {
            check(value.isDeleted && value.habitId === old.habitId && value.day === old.day &&
                value.createdAt === old.createdAt, "immutable", 409)
        }
        return { input: v, row, value, old }
    })
    validateEdits(c, edits, observed, files)

    const changedAt = c.advance()
    const changes = edits.map(({ input, row }) => {
        const target = row || c.create("ot_records")
        const revision = target.getInt("revision") + 1
        target.set("bucket", input.collection)
        target.set("localId", input.id)
        target.set("payload", input.payload)
        target.set("operationId", q.operationId)
        target.set("importId", c.importId)
        target.set("revision", revision)
        target.set("changedAt", changedAt)
        c.tx.save(target)
        return { collection: input.collection, id: input.id, revision: String(revision), changedAt: String(changedAt) }
    })
    const receipt = { operationId: q.operationId, importId: c.importId, changes }
    const log = c.create("ot_operations")
    log.set("operationId", q.operationId)
    log.set("fingerprint", fingerprint)
    log.set("receipt", JSON.stringify(receipt))
    c.tx.save(log)
    return { receipt }
}

// Type-check first so quoted numbers cannot pass as Longs. Always reject duplicate top-level keys
// and keep wide integer literals exact for lifecycle checks.
function decoded(text, collection) {
    const topLevel = scanTopLevelJsonObject(text)
    check(topLevel !== null)
    const value = parse(text)
    check(value && typeof value === "object" && !Array.isArray(value))
    const schema = { ...base, ...fields[collection] }
    check(Object.keys(value).length === Object.keys(schema).length)
    for (const name of Object.keys(schema)) {
        check(schema[name](value[name]))
        if (typeof value[name] !== "number") continue
        const literal = topLevel.numberLiterals[name]
        check(literal && /^(0|-?[1-9]\d*)$/.test(literal) && Number(literal) === value[name])
        const negative = literal[0] === "-"
        const digits = negative ? literal.slice(1) : literal
        const limit = negative ? "9223372036854775808" : "9223372036854775807"
        check(digits.length < limit.length || digits.length === limit.length && digits <= limit)
        if (!Number.isSafeInteger(value[name])) {
            value[name] = literal
        }
    }
    return value
}

function scanTopLevelJsonObject(text) {
    if (typeof text !== "string") return null
    let i = 0
    const len = text.length
    const skipWs = () => {
        while (i < len && (text[i] === " " || text[i] === "\t" || text[i] === "\r" || text[i] === "\n")) i++
    }
    const readString = () => {
        if (text[i] !== '"') return null
        const start = i
        i++
        while (i < len) {
            const ch = text[i]
            if (ch === "\\") { i += 2; continue }
            if (ch === '"') {
                i++
                try { return JSON.parse(text.slice(start, i)) } catch (_) { return null }
            }
            i++
        }
        return null
    }
    const skipValue = () => {
        skipWs()
        if (i >= len) return false
        const ch = text[i]
        if (ch === '"') return readString() !== null
        if (ch === "{" || ch === "[") {
            let depth = 0
            while (i < len) {
                const c = text[i]
                if (c === '"') { if (readString() === null) return false; continue }
                if (c === "{" || c === "[") depth++
                else if (c === "}" || c === "]") { depth--; i++; if (depth === 0) return true; continue }
                i++
            }
            return false
        }
        const start = i
        while (i < len && text[i] !== "," && text[i] !== "}" && text[i] !== "]" &&
            text[i] !== " " && text[i] !== "\t" && text[i] !== "\r" && text[i] !== "\n") {
            i++
        }
        return i > start
    }
    skipWs()
    if (text[i] !== "{") return null
    i++
    const seenKeys = new Set()
    const numberLiterals = Object.create(null)
    while (i < len) {
        skipWs()
        if (text[i] === "}") {
            i++
            skipWs()
            return i === len ? { numberLiterals } : null
        }
        const key = readString()
        if (key === null || seenKeys.has(key)) return null
        seenKeys.add(key)
        skipWs()
        if (text[i] !== ":") return null
        i++
        skipWs()
        const valueStart = i
        if (!skipValue()) return null
        const rawValue = text.slice(valueStart, i)
        if (/^-?\d+$/.test(rawValue)) {
            numberLiterals[key] = rawValue
        }
        skipWs()
        if (text[i] === ",") { i++; continue }
        if (text[i] === "}") {
            i++
            skipWs()
            return i === len ? { numberLiterals } : null
        }
        return null
    }
    return null
}

function compareTime(a, b) {
    if (a === b) return 0
    const left = String(a)
    const right = String(b)
    const negative = left[0] === "-"
    if (negative !== (right[0] === "-")) return negative ? -1 : 1
    const order = left.length - right.length || (left < right ? -1 : 1)
    return negative ? -order : order
}

const string = v => typeof v === "string"
const bool = v => typeof v === "boolean"
const integer = v => Number.isInteger(v) && v >= -2147483648 && v <= 2147483647
const long = Number.isInteger
const nullable = type => v => v === null || type(v)
const oneOf = (...values) => v => values.includes(v)
const recurrence = oneOf("NONE", "DAILY", "WEEKLY", "MONTHLY", "YEARLY", "EVERY_WEEKDAY")
const base = { id: key, isDeleted: bool, createdAt: long, updatedAt: long }
const fields = {
    categories: { name: string, icon: string, sortOrder: integer },
    tags: { name: string, color: nullable(string) },
    tasks: {
        title: string, content: string, subtasks: string, priority: oneOf("HIGH", "MEDIUM", "LOW", "NONE"),
        deadline: nullable(long), endDeadline: nullable(long), notifyBeforeValue: integer,
        notifyBeforeUnit: oneOf("NONE", "DAYS", "WEEKS", "MONTHS"),
        recurrenceType: recurrence, recurrenceInterval: integer, recurrenceAnchorDay: nullable(integer),
        status: oneOf("TODO", "IN_PROGRESS", "DONE"), completedAt: nullable(long), isStarred: bool, isShortlisted: bool,
        section: nullable(string), isUrgent: bool, isImportant: bool, categoryId: key, isAllDay: bool,
        sourceExternalId: nullable(string), sourceNoteId: nullable(key), location: string, url: string,
        organizer: string, eventStatus: string, attendees: string, durationReminders: string, dateReminders: string,
        lifecycleId: key, completionId: nullable(key), advanceFrom: nullable(long),
    },
    attachments: {
        ownerType: string, ownerId: key, kind: string, version: string, generation: nullable(string),
        mimeType: string, fileName: string, fileSizeBytes: long, width: integer, height: integer, sortOrder: integer,
    },
    task_tags: { taskId: key, tagId: key },
    notes: { title: string, content: string, isPinned: bool, isArchived: bool, tagIds: string, linkedNoteIds: string },
    countdowns: {
        title: string, targetDate: long, countdownType: oneOf("HOLIDAY", "BIRTHDAY", "ANNIVERSARY", "COUNTDOWN"),
        countingMode: oneOf("COUNTDOWN", "COUNT_UP"), reminders: string,
        recurrenceType: recurrence, recurrenceInterval: integer, recurrenceDaysOfWeek: string,
        smartListVisibility: oneOf("ON_THE_DAY", "THREE_DAYS_EARLY", "SEVEN_DAYS_EARLY", "ALWAYS", "DO_NOT_SHOW"),
        isCompleted: bool,
    },
    task_completions: {
        taskId: key, title: string, categoryId: key, categoryName: string, completedAt: long, occurrenceAt: nullable(long),
    },
    habits: {
        title: string, icon: string, timeOfDay: oneOf("NONE", "MORNING", "DAYTIME", "EVENING"),
        timesPerDay: integer, sortOrder: integer,
    },
    habit_checks: { habitId: key, day: long },
}

function utf8ByteLength(text) {
    let bytes = 0
    for (let i = 0; i < text.length; i++) {
        const code = text.charCodeAt(i)
        if (code <= 0x7f) {
            bytes += 1
        } else if (code <= 0x7ff) {
            bytes += 2
        } else if (code >= 0xd800 && code <= 0xdbff && i + 1 < text.length) {
            const next = text.charCodeAt(i + 1)
            if (next >= 0xdc00 && next <= 0xdfff) {
                bytes += 4
                i++
            } else {
                bytes += 3
            }
        } else {
            bytes += 3
        }
    }
    return bytes
}

function scalarUtf8Bytes(record) {
    let total = 0
    for (const k of Object.keys(record)) {
        const val = record[k]
        total += utf8ByteLength(val === null ? "null" : String(val))
    }
    return total
}

const syncNonBlank = /[^\u0009-\u000d\u001c-\u001f \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]/
const isSyncBlank = s => !syncNonBlank.test(s)

function canonicalSubtasksOrNull(raw) {
    if (!string(raw)) return null
    let items
    try {
        items = parse(raw)
    } catch (_) {
        return null
    }
    if (!Array.isArray(items)) return null
    for (const item of items) {
        if (!item || typeof item !== "object" || Array.isArray(item)) return null
        if (Object.keys(item).length !== 3 || !string(item.id) || !string(item.text) || !bool(item.isChecked)) return null
    }
    return JSON.stringify(items.map(item => ({ id: item.id, text: item.text, isChecked: item.isChecked })))
}

function hasStrictSubtaskIdentities(raw) {
    const items = parse(raw)
    if (!Array.isArray(items)) return false
    const seen = new Set()
    for (const item of items) {
        if (!item || typeof item !== "object" || Array.isArray(item)) return false
        if (Object.keys(item).length !== 3 || !string(item.id) || !string(item.text) || !bool(item.isChecked)) return false
        if (isSyncBlank(item.id) || isSyncBlank(item.text) || seen.has(item.id)) return false
        seen.add(item.id)
    }
    return true
}

function payload(input) {
    check(string(input.payload) && input.payload.length <= 1048576)
    const v = decoded(input.payload, input.collection)
    check(scalarUtf8Bytes(v) <= 1040000)
    check(v.id === input.id)
    if (input.collection === "categories") {
        check(!v.isDeleted || v.id !== "00000000-0000-0000-0000-000000000001")
    } else if (input.collection === "tasks") {
        check(v.title && (v.endDeadline === null || v.deadline !== null && compareTime(v.endDeadline, v.deadline) >= 0))
        check(v.status === "DONE" ? !v.isShortlisted : v.completedAt === null)
        check(v.recurrenceAnchorDay === null || v.deadline !== null &&
            ["MONTHLY", "YEARLY"].includes(v.recurrenceType) && v.recurrenceAnchorDay >= 1 && v.recurrenceAnchorDay <= 31)
        check(v.completionId === null || !v.isDeleted && v.lifecycleId === v.completionId)
        check(v.advanceFrom === null || v.completionId && v.status !== "DONE" && v.recurrenceType !== "NONE" &&
            v.deadline !== null && compareTime(v.deadline, v.advanceFrom) > 0)
        const items = parse(v.subtasks)
        check(Array.isArray(items) && items.every(item => item && typeof item === "object" && !Array.isArray(item) &&
            Object.keys(item).length === 3 && string(item.id) && string(item.text) && bool(item.isChecked)))
        check(v.subtasks === JSON.stringify(items.map(item => ({ id: item.id, text: item.text, isChecked: item.isChecked }))))
    } else if (input.collection === "notes") {
        for (const list of [v.tagIds, v.linkedNoteIds]) {
            const ids = parse(list)
            check(Array.isArray(ids) && ids.every(key) && new Set(ids).size === ids.length)
            check(list === JSON.stringify(ids))
        }
        check(!parse(v.linkedNoteIds).includes(v.id))
    } else if (input.collection === "task_tags") {
        check(!v.taskId.includes(":") && !v.tagId.includes(":") && v.id === v.taskId + ":" + v.tagId)
    } else if (input.collection === "task_completions") {
        check(v.occurrenceAt === null || v.id === v.taskId + ":" + v.occurrenceAt)
    } else if (input.collection === "habits") {
        check(v.title && v.timesPerDay >= 1 && v.timesPerDay <= 99)
    }
    return v
}

function validateEdits(c, edits, observed, files) {
    const task = edits.find(e => e.input.collection === "tasks")
    const history = edits.find(e => e.input.collection === "task_completions")
    check(edits.length === 1 || task && history)
    if (history) check(!history.row, "immutable", 409)
    if (c.importId) check(edits.length === 1)
    else if (history || task) validateCompletion(task, history)

    const { input, value, old } = edits[0]
    function requireLive(collection, id) {
        // Seed callbacks can observe just the target. Check each parent in this transaction.
        const row = c.importId ? c.record(collection, id) : observed(collection, id)
        check(row && !parse(row.getString("payload")).isDeleted, "parent", 409)
    }
    if (task && !task.value.isDeleted) {
        requireLive("categories", task.value.categoryId)
        const oldCanonical = task.old ? canonicalSubtasksOrNull(task.old.subtasks) : null
        if (!(oldCanonical !== null && oldCanonical === task.value.subtasks)) {
            check(hasStrictSubtaskIdentities(task.value.subtasks))
        }
    }
    if (input.collection === "task_tags" && !value.isDeleted) {
        requireLive("tasks", value.taskId)
        requireLive("tags", value.tagId)
    } else if (input.collection === "attachments") {
        if (!value.isDeleted) requireLive("tasks", value.ownerId)
        files.validate(c, value, old)
    }
}

function validateCompletion(task, history) {
    check(task)
    const { value, old } = task
    const done = value.status === "DONE"
    if (!history) {
        check(value.completionId === null && value.advanceFrom === null)
        check(!done || value.isDeleted || old && old.status === "DONE")
        if (old) {
            const reopening = old.status === "DONE" && !done
            check(reopening ? value.lifecycleId !== old.lifecycleId : value.lifecycleId === old.lifecycleId)
        }
        return
    }
    const event = history.value
    check(!event.isDeleted && event.taskId === value.id && event.id === value.lifecycleId)
    check(value.isDeleted ? done && value.completionId === null && value.advanceFrom === null
        : value.completionId === event.id)

    // occurrenceAt identifies the credit. The edited advanceFrom is checked against the new deadline in payload().
    const advances = event.occurrenceAt !== null && value.status === "TODO" && value.advanceFrom !== null
    if (!old) {
        check(done || advances)
        return
    }
    check(!old.isDeleted, "deleted", 409)
    check(old.status !== "DONE" && value.lifecycleId !== old.lifecycleId, "stale", 409)
    const recurring = old.recurrenceType !== "NONE" && old.deadline !== null
    if (event.occurrenceAt === null) {
        check(!recurring && done)
        return
    }
    check(recurring && compareTime(event.occurrenceAt, old.deadline) >= 0, "stale", 409)
    check(advances || done && value.recurrenceType === "NONE")
}

module.exports = { capabilities, handle }
