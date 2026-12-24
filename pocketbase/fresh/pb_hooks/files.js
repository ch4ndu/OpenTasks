const types = ["image/jpeg", "image/png", "image/webp"]
const maxBytes = 5 * 1024 * 1024

function prepare(e, q, check) {
    const files = e.findUploadedFiles("file")
    check(files && files.length === 1 && types.includes(q.mimeType))
    const file = files[0]
    check(file.size > 0 && file.size <= maxBytes && String(file.size) === q.sizeBytes)
    return file
}

function lookup(c, taskId, attachmentId, version) {
    c.key(taskId)
    const row = c.find("ot_images", "attachmentId = {:a} && version = {:v}",
        { a: c.key(attachmentId), v: c.key(version) })
    c.check(!row || row.getString("taskId") === taskId, "parent", 409)
    return row
}

function field(row) {
    return row.getString("mimeType").slice("image/".length)
}

function isValidAttachmentFileName(name) {
    if (typeof name !== "string" || name === "." || name === "..") return false
    if (/[/\\\x00-\x1f\x7f-\x9f]/.test(name)) return false
    return /[^\u0009-\u000d\u001c-\u001f \u00a0\u1680\u2000-\u200a\u2028\u2029\u202f\u205f\u3000\ufeff]/.test(name)
}

function validate(c, v, old) {
    c.check(v.ownerType === "task" && v.kind === "image" && v.sortOrder >= 0)
    c.check(!old || old.ownerId === v.ownerId, "parent", 409)
    if (v.isDeleted && old && v.version) {
        c.check(v.version === old.version && v.generation === old.generation, "generation", 409)
    }
    if (!v.version) {
        c.check(v.isDeleted && v.generation === null)
        if (!v.fileName && !v.mimeType && !v.fileSizeBytes && !v.width && !v.height) return
    }
    c.check(isValidAttachmentFileName(v.fileName))
    c.check(types.includes(v.mimeType) && v.fileSizeBytes > 0 && v.fileSizeBytes <= maxBytes &&
        v.width > 0 && v.height > 0 && v.width <= 16384 && v.height <= 16384 && v.width * v.height <= 64000000)
    if (!v.version) return
    const row = lookup(c, v.ownerId, v.id, v.version)
    c.check(row && row.getString("generation") === v.generation && (v.isDeleted || row.getString(field(row))) &&
        row.getString("mimeType") === v.mimeType && row.getInt("sizeBytes") === v.fileSizeBytes, "generation", 409)
}

function handle(c, q, file) {
    const { taskId, attachmentId, version } = q
    let row = lookup(c, taskId, attachmentId, version)
    const upload = q.action === "upload"
    const cleanup = q.action === "deleteImage"
    const target = upload || cleanup
        ? c.observed("attachments", attachmentId, q.attachmentRevision)
        : c.record("attachments", attachmentId)
    const attachment = target && JSON.parse(target.getString("payload"))
    c.check(!attachment || attachment.ownerId === taskId, "parent", 409)
    const tombstone = attachment && attachment.isDeleted
    if (cleanup) {
        c.check(!c.importId, "closed", 409)
        c.check(tombstone, "tombstone", 409)
        // A lost upload may have no published pointer. Only absence can succeed without a generation.
        if (q.generation === undefined || q.generation === null || q.generation === "") {
            c.check(!row || !row.getString(field(row)), "generation", 409)
            return { deleted: true }
        }
        c.check(row && row.getString("generation") === q.generation, "generation", 409)
        // Keep the spent version reserved, even after storage cleanup or a lost acknowledgement.
        if (row.getString(field(row))) {
            row.set(field(row), "")
            c.tx.save(row)
            c.advance()
        }
        return { deleted: true }
    }

    if (tombstone) {
        c.check(q.action === "image", "parent", 409)
    } else {
        const parent = upload ? c.observed("tasks", taskId, q.taskRevision) : c.record("tasks", taskId)
        c.check(parent && !JSON.parse(parent.getString("payload")).isDeleted, "parent", 409)
    }

    if (upload) {
        c.check(!c.importId || c.phase === "importing", "closed", 409)
        c.check(!row, "versionExists", 409)
        row = c.create("ot_images")
        row.set("attachmentId", attachmentId)
        row.set("taskId", taskId)
        row.set("version", version)
        row.set("generation", String(c.advance()))
        row.set("importId", c.importId)
        row.set("mimeType", q.mimeType)
        row.set("sizeBytes", file.size)
        row.set(field(row), file)
        c.tx.save(row)
    }

    if (!row || !row.getString(field(row))) {
        c.check(q.action === "image", "missing", 404)
        return { image: null }
    }
    const generation = row.getString("generation")
    const mimeType = row.getString("mimeType")
    if (q.action === "download") {
        c.check(generation === q.generation, "generation", 409)
        return { path: row.baseFilesPath() + "/" + row.getString(field(row)), mimeType }
    }
    return { image: { taskId, attachmentId, version, generation, mimeType, sizeBytes: String(row.getInt("sizeBytes")) } }
}

// Stream only the server-resolved key. No bearer token in a file URL or public view rule.
function send(e, result) {
    const fs = $app.newFilesystem()
    try {
        const reader = fs.getReader(result.path)
        try {
            e.response.header().set("Cache-Control", "private, no-store")
            return e.stream(200, result.mimeType, reader)
        } finally {
            reader.close()
        }
    } finally {
        fs.close()
    }
}

module.exports = { prepare, validate, handle, send }
