import NovaCore

let core = Core()
let ctx = TurnContext(
    tainted: false,
    holdsAttachment: false,
    source: .brain,
    frontApp: nil,
    targetApp: nil
)
print("set_alarm -> \(core.decide(tool: "set_alarm", ctx: ctx))")
print("send_email -> \(core.decide(tool: "send_email", ctx: ctx))")
