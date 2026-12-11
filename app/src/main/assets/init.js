(() => {
let nextRequest = 0;
const pending = new Map();
window.__nativeReply = (id, ok, payload) => {
  const callback = pending.get(id);
  if (!callback) return;
  pending.delete(id);
  clearTimeout(callback.timer);
  if (ok) {
    try { callback.resolve(JSON.parse(payload)); } catch { callback.reject(new Error("Invalid native response")); }
  } else callback.reject(new Error(payload));
};
function callRpc(verb, args) {
  return new Promise((resolve, reject) => {
    const id = String(++nextRequest);
    const timer = setTimeout(() => { pending.delete(id); reject(new Error("Native operation timed out")); }, 120000);
    pending.set(id, {resolve, reject, timer});
    window.Android.callRpc(verb, JSON.stringify(args), id);
  });
}

window["NATIVE_GATE"] = {
  
  async start_daemon(daemon_args) {
    await callRpc("start_daemon", [daemon_args]);
  },

  async restart_daemon(daemon_args) {
    await callRpc("restart_daemon", [daemon_args]);
  },

  async set_exit_constraint(exit) {
    await callRpc("set_exit_constraint", [exit]);
  },

  async stop_daemon() {
    await this.daemon_rpc("stop", []);
  },

  async logout() {
    // Android uses the engine directly; the UI handles clearing credentials.
    await this.stop_daemon();
  },

  async is_running() {
    try {
      return (await this.daemon_rpc("conn_info", [])).state !== "Disconnected";
    } catch (e) {
      return false;
    }
  },

  async daemon_rpc(method, args) {
    const req = { jsonrpc: "2.0", method: method, params: args, id: 1 };
    const resp = await callRpc("daemon_rpc", [JSON.stringify(req)]);
    if (resp.error) {
      throw resp.error.message;
    }
    return resp.result;
  },

  async price_points() {
    return await this.daemon_rpc("price_points", []);
  },

  async basic_price_points() {
    return await this.daemon_rpc("basic_price_points", []);
  },

  async create_invoice(secret, days) {
    return {
      id: JSON.stringify([secret, days, "unlimited"]),
      methods: await this.daemon_rpc("payment_methods", []),
    };
  },

  async create_basic_invoice(secret, days) {
    return {
      id: JSON.stringify([secret, days, "basic"]),
      methods: await this.daemon_rpc("payment_methods", []),
    };
  },

  async pay_invoice(id, method) {
    try {
      // Parse the id to extract secret and days
      const [secret, days, level] = JSON.parse(id);

      // Call the daemon_rpc with create_payment method
      const url = await this.daemon_rpc(level === "basic" ? "create_basic_payment" : "create_payment", [
        secret,
        days,
        method,
      ]);

      // Open the URL using the android bridge
      await callRpc("open_browser", [url]);
    } catch (e) {
      throw String(e);
    }
  },

  async sync_app_list() {
    const result = await callRpc("get_app_list", []);
    result.sort((a, b) => a.friendly_name.localeCompare(b.friendly_name));
    return result;
  },

  async get_app_icon_url(id) {
    return await callRpc("get_app_icon", [id]);
  },

  async export_debug_pack(email) {
    await callRpc("export_logs", []);
  },

  async get_debug_pack() {
    return await callRpc("get_debug_logs", []);
  },

  async get_basic_info(secret) {
    const limit = await this.daemon_rpc("basic_mb_limit", []);
    const show = await this.daemon_rpc("ab_test", ["basic", secret]);
    if (show) {
      return {
        "bw_limit": limit,
      }
    } else {
      return null
    }
  },

  async vpn_protection_status() { return await callRpc("vpn_protection_status", []); },

  async open_vpn_settings() { await callRpc("open_vpn_settings", []); },

  async open_browser(url) {
        await callRpc("open_browser", [url]);
  },

  async get_lan_addresses() {
    return await callRpc("get_lan_addresses", []);
  },

  // Properties required by the interface
  supports_listen_all: true,
  supports_app_whitelist: true,
  supports_prc_whitelist: false,
  supports_proxy_mode: true,
  supports_proxy_conf: false,
  supports_vpn_conf: false,
  supports_autoupdate: true,

  async get_native_info() {
    return {
      platform_type: "android",
      platform_details: "Android",
      version: window.Android.jsVersion(),
    };
  },
};

window.dispatchEvent(new Event("native_gate_ready"));

})();
