routerAdd("GET", "/api/opentasks/v1/capabilities", (e) => {
    const api = require(`${__hooks}/opentasks.js`)
    e.response.header().set("Cache-Control", "no-store")
    return e.json(200, api.capabilities($app))
})

routerAdd("POST", "/api/opentasks/v1/sync", (e) => {
    const api = require(`${__hooks}/opentasks.js`)
    const files = require(`${__hooks}/files.js`)
    return api.handle(e, files)
}, $apis.requireAuth("users"))
