/*
 * Tizen Samsung TV driver for Hubitat.
 *
 * Power on/off (idempotent, with WOL fallback when unreachable), HDMI1
 * input switch, and raw remote-key passthrough, talking directly to the
 * TV's local REST status API (:8001) and remote-control websocket
 * (:8002) - no SmartThings/cloud dependency.
 */
import groovy.json.JsonOutput
import groovy.json.JsonSlurper
import groovy.transform.Field

@Field static final String DRIVER_VERSION = '0.1.0'
// The TV's pairing popup stays up for 30s, during which a send makes no progress.
@Field static final long STALE_QUEUE_MS = 35000
@Field static final String KEY_POWER = 'KEY_POWER'
@Field static final String KEY_SOURCE = 'KEY_SOURCE'
@Field static final String KEY_LEFT = 'KEY_LEFT'
@Field static final String KEY_UP = 'KEY_UP'
@Field static final String KEY_DOWN = 'KEY_DOWN'
@Field static final String KEY_ENTER = 'KEY_ENTER'

metadata {
    definition(
        name: 'Samsung Tizen TV Control',
        namespace: 'hugoh',
        author: 'Hugo Haas',
        importUrl: 'https://github.com/hugoh/samsung-tizen-tv-control/blob/main/hubitat/SamsungTizenTvControl.groovy',
        singleThreaded: true
    ) {
        capability 'Switch'
        capability 'Actuator'
        capability 'Refresh'

        command 'inputHdmi1'
        command 'sendKey', ['string']
    }

    preferences {
        input name: 'deviceIp', type: 'text', title: 'TV IP address', required: true
        input name: 'tvWsToken', type: 'text',
            title: 'Pairing token (auto-populated after first pairing)', required: false
        input name: 'wolMac', type: 'text',
            title: 'MAC address for WOL (optional override, e.g. AABBCCDDEEFF)', required: false
        input name: 'logEnable', type: 'bool', title: 'Enable debug logging', defaultValue: false
    }
}

void installed() {
    updated()
}

void updated() {
    log.info("updated: deviceIp=${deviceIp}, driverVersion=${DRIVER_VERSION}")
    try {
        httpGet([uri: "http://${deviceIp}:8001/api/v2/", timeout: 5]) { resp ->
            String mac = resp.data.device.wifiMac
            if (mac) {
                String dni = mac.replaceAll(':', '').toUpperCase()
                if (device.deviceNetworkId != dni) {
                    device.deviceNetworkId = dni
                }
            }
        }
    } catch (Exception ex) {
        log.warn("updated: could not reach TV to fetch MAC (${ex.message})")
    }
}

boolean sendWol() {
    String mac = (wolMac ?: device.deviceNetworkId)?.replaceAll('[^0-9A-Fa-f]', '')
    if (!(mac ==~ /[0-9A-Fa-f]{12}/)) {
        log.warn('sendWol: no valid MAC address known - run updated() while the TV is reachable first, ' +
            'or set the wolMac preference')
        return false
    }
    hubitat.device.HubAction wol = new hubitat.device.HubAction(
        "wake on lan ${mac}",
        hubitat.device.Protocol.LAN,
        null)
    sendHubCommand(wol)
    true
}

void refresh() {
    sendEvent(name: 'switch', value: getPowerState() == 'on' ? 'on' : 'off')
}

String getPowerState() {
    String result = queryPowerStateOnce()
    if (result == null) {
        pauseExecution(1000)
        result = queryPowerStateOnce()
    }
    result ?: 'unreachable'
}

private String queryPowerStateOnce() {
    try {
        String result = 'off'
        httpGet([uri: "http://${deviceIp}:8001/api/v2/", timeout: 5]) { resp ->
            result = resp.data.device.PowerState == 'on' ? 'on' : 'off'
        }
        return result
    } catch (Exception ex) {
        logDebug("queryPowerStateOnce: failed (${ex.message})")
        return null
    }
}

void on() {
    String power = getPowerState()
    if (power == 'on') {
        logDebug('on: already on')
        sendEvent(name: 'switch', value: 'on')
    } else if (power == 'off') {
        logDebug('on: reachable but off, sending KEY_POWER')
        pressPower()
        sendEvent(name: 'switch', value: 'on')
    } else {
        logDebug('on: unreachable, sending WOL')
        if (sendWol()) {
            sendEvent(name: 'switch', value: 'on')
        }
    }
}

void off() {
    String power = getPowerState()
    if (power == 'off' || power == 'unreachable') {
        logDebug('off: already off or unreachable')
    } else {
        pressPower()
    }
    sendEvent(name: 'switch', value: 'off')
}

boolean isSending() {
    state.sendingSince != null && now() - state.sendingSince < STALE_QUEUE_MS
}

void pressPower() {
    // KEY_POWER is a toggle: a second queued press would undo the first.
    if (!(isSending() && state.pendingKeys?.contains(KEY_POWER))) {
        enqueueKeys([KEY_POWER])
    }
}

void enqueueKeys(List<String> keys) {
    boolean busy = isSending()
    state.pendingKeys = (busy ? state.pendingKeys ?: [] : []) + keys
    if (!busy) {
        connect()
    }
}

String keyMessage(String key) {
    JsonOutput.toJson([
        method: 'ms.remote.control',
        params: [
            Cmd: 'Click',
            DataOfCmd: key,
            Option: false,
            TypeOfRemote: 'SendRemoteKey',
        ],
    ])
}

void connect() {
    state.sendingSince = now()
    state.remove('expectedClose')
    String name = 'Hubitat Tizen TV'.bytes.encodeBase64()
    String url = "wss://${deviceIp}:8002/api/v2/channels/samsung.remote.control?name=${name}"
    String token = tvWsToken ?: state.token
    if (token) {
        url += "&token=${token}"
    }
    interfaces.webSocket.connect([ignoreSSLIssues: true], url)
}

void inputHdmi1() {
    enqueueKeys([KEY_SOURCE, KEY_LEFT, KEY_UP, KEY_UP, KEY_DOWN, KEY_ENTER])
}

void sendNextQueuedKey() {
    if (state.pendingKeys) {
        connect()
    } else {
        state.remove('sendingSince')
    }
}

void sendKey(String key) {
    enqueueKeys([key])
}

void parse(String message) {
    Map resp = new JsonSlurper().parseText(message)
    logDebug("parse: event=${resp.event}")
    if (resp.event == 'ms.channel.connect') {
        String newToken = resp.data?.token
        if (newToken && newToken != state.token) {
            state.token = newToken
            device.updateSetting('tvWsToken', [type: 'text', value: newToken])
            log.info('parse: pairing token updated')
        }
        List pending = state.pendingKeys
        if (pending) {
            interfaces.webSocket.sendMessage(keyMessage(pending[0]))
            state.pendingKeys = pending.drop(1)
            state.expectedClose = true
            interfaces.webSocket.close()
            runIn(1, 'sendNextQueuedKey')
        }
    } else if (resp.event in ['ms.channel.unauthorized', 'ms.channel.timeOut']) {
        abortSending("parse: TV refused the connection (${resp.event}) - approve the pairing popup on the TV")
    }
}

void webSocketStatus(String message) {
    logDebug("webSocketStatus: ${message}")
    if (message == 'status: open') {
        return
    }
    if (state.expectedClose) {
        return
    }
    abortSending("webSocketStatus: ${message}")
}

void abortSending(String reason) {
    log.warn(reason)
    state.remove('pendingKeys')
    state.remove('sendingSince')
    state.expectedClose = true
    interfaces.webSocket.close()
    refresh()
}

void logDebug(String msg) {
    if (logEnable) { log.debug(msg) }
}
