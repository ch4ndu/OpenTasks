// Fresh PocketBase 0.40.6 only. The hooks are the sole client access path.
migrate((app) => {
    const users = app.findCollectionByNameOrId("users")
    if (users.type !== "auth") throw new Error("OpenTasks requires the users auth collection")
    const locked = { listRule: null, viewRule: null, createRule: null, updateRule: null, deleteRule: null }
    for (const rule of Object.keys(locked)) users[rule] = null
    app.save(users)

    const text = (name, max = 1500) => ({ name, type: "text", max })
    const number = (name) => ({ name, type: "number", onlyInt: true, min: 0 })
    function create(name, fields, indexes) {
        const collection = new Collection({ type: "base", name, ...locked, fields, indexes })
        app.save(collection)
        return collection
    }
    function owned(name, key, fields, indexes = []) {
        const owner = { name: "owner", type: "relation", collectionId: users.id, required: true, maxSelect: 1 }
        create(name, [owner, ...fields], [
            `CREATE UNIQUE INDEX idx_${name}_key ON ${name} (${key})`,
            ...indexes,
        ])
    }

    const meta = create("ot_meta", [text("instance", 32), number("protocol")], [])
    const server = new Record(meta)
    server.set("instance", $security.randomString(32))
    server.set("protocol", 1)
    app.save(server)

    owned("ot_accounts", "owner", [
        text("phase"), text("importId"), text("digest"), number("sequence"),
    ])
    owned("ot_records", "owner, bucket, localId", [
        text("bucket"), text("localId"), text("payload", 1048576),
        number("revision"), number("changedAt"), text("operationId"), text("importId"),
    ], ["CREATE INDEX idx_ot_page ON ot_records (owner, bucket, changedAt, localId)"])
    owned("ot_operations", "owner, operationId", [
        text("operationId"), text("fingerprint"), text("receipt", 16384),
    ])
    owned("ot_images", "owner, attachmentId, version", [
        text("taskId"), text("attachmentId"), text("version"), text("generation"), text("importId"),
        text("mimeType"), number("sizeBytes"),
        // A single allowed MIME per field binds the declared type to PocketBase's content check.
        ...["jpeg", "png", "webp"].map(name => ({
            name, type: "file", protected: true, maxSelect: 1, maxSize: 5242880, mimeTypes: ["image/" + name],
        })),
    ])
}, () => {
    throw new Error("Restore coordinated OpenTasks data and file backups to roll back this migration")
})
