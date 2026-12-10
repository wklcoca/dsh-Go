package io.github.ccch1mneyyy.dsh_app.rootexec

import io.github.ccch1mneyyy.dsh_app.phone.PhoneGuest
import java.io.File
import java.io.IOException
import java.nio.file.Files

/**
 * The guest side of root exec: a tiny Node CLI written into the rootfs at each root-mode launch.
 *
 *  - `/usr/local/bin/dsh-root` (0755): reads `/var/lib/dsh-app/root/bridge.json` (0600) for this
 *    launch's abstract socket / loopback port and token, then calls the `root_exec` bridge tool.
 *  - `/var/lib/dsh-app/root/bridge.json` (0600): written by [RootExecBridge] and removed on stop.
 *
 * The relay uses the same abstract-socket-then-loopback order as PhoneGuest's relay, including
 * proot's direct-mode path mapping (`dsh.go.direct`), so no secret is ever baked into the script.
 */
object RootExecGuest {
    const val CLIENT_PATH = "/usr/local/bin/dsh-root"
    const val STATE_DIR = "/var/lib/dsh-app/root"
    const val CONFIG = "$STATE_DIR/bridge.json"

    /** Writes the CLI at 0755. A missing/unwritable directory aborts the bridge mount. */
    fun writeClient(rootfs: File) {
        val client = PhoneGuest.guestFile(rootfs, CLIENT_PATH)
        val dir = client.parentFile
        if (Files.isSymbolicLink(dir.toPath())) throw IOException("refusing symlinked ${dir.path}")
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create ${dir.path}")
        // An upgrade can leave dsh-root as a guest-absolute symlink (e.g. /root/tools/dsh-root.cjs).
        // Write the client to that guest file instead of fighting the link; the link then resolves.
        val target = guestSymlinkTarget(client, rootfs)
        writeAtomic(target, CLIENT_JS, executable = true, rootfs = rootfs)
    }

    /** Writes this launch's endpoint and token at 0600. */
    fun writeConfig(rootfs: File, endpoint: PhoneGuest.Endpoint) {
        val dir = PhoneGuest.guestFile(rootfs, STATE_DIR)
        if (Files.isSymbolicLink(dir.toPath()) || (dir.exists() && !dir.isDirectory)) dir.delete()
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("could not create ${dir.path}")
        writeAtomic(File(dir, "bridge.json"), PhoneGuest.config(endpoint), executable = false, rootfs = rootfs)
    }

    fun clearConfig(rootfs: File) {
        try {
            PhoneGuest.guestFile(rootfs, CONFIG).delete()
        } catch (_: Exception) {
        }
    }

    /** Maps a guest-absolute symlink (dsh-root -> /root/...) to the real file inside this rootfs. */
    private fun guestSymlinkTarget(client: File, rootfs: File): File {
        val path = client.toPath()
        if (!Files.isSymbolicLink(path)) return client
        val link = runCatching { Files.readSymbolicLink(path).toString() }.getOrNull() ?: return client
        if (!link.startsWith("/")) return client
        val target = File(rootfs, link.trimStart('/'))
        target.parentFile?.mkdirs()
        return if (target.parentFile?.isDirectory == true) target else client
    }

    private fun writeAtomic(file: File, text: String, executable: Boolean, rootfs: File) {
        // An upgrade can leave dsh-root as a symlink to the previous runtime's copy. Write through
        // it when its target stays inside this rootfs; otherwise replace the link itself.
        val dest = file
        val tmp = File(dest.parentFile, ".${dest.name}.dsh-app-${System.nanoTime()}.tmp")
        try {
            tmp.createNewFile()
            tmp.setReadable(false, false)
            tmp.setWritable(false, false)
            tmp.setExecutable(false, false)
            if (executable) {
                tmp.setReadable(true, false)
                tmp.setExecutable(true, false)
            } else {
                tmp.setReadable(true, true)
            }
            tmp.setWritable(true, true)
            tmp.writeText(text)
            if (!tmp.renameTo(dest)) throw IOException("could not replace ${dest.path}")
        } finally {
            if (tmp.exists()) tmp.delete()
        }
    }


    // Written without a dollar sign so the Kotlin raw string needs no escaping. Carries no secret:
    // the endpoint and token are read from the 0600 bridge.json at run time.
    // l10n:keep agent tool client
    const val CLIENT_JS = """#!/usr/bin/env node
'use strict'
// dsh-root: 在 proot 之外、以真 root 执行命令（App 侧 su）。读取 App 启动时写入的
// /var/lib/dsh-app/root/bridge.json，连到专用抽象 socket 调用 root_exec 工具。
// 由 App 在 root 模式启动时写入，每次启动覆盖；在 guest 内的修改不会保留。
const fs = require('fs')
const net = require('net')
const CFG = '/var/lib/dsh-app/root/bridge.json'

let cfg
try {
  const direct = globalThis[Symbol.for('dsh.go.direct')]
  const path = direct && typeof direct.toHost === 'function' ? direct.toHost(CFG) : CFG
  cfg = JSON.parse(fs.readFileSync(path, 'utf8'))
} catch (e) {
  console.error('root exec 通道未就绪（' + CFG + '）：' + (e.code || e.message))
  process.exit(3)
}

const argv = process.argv.slice(2)
let background = false
let timeoutMs = 120000
const parts = []
for (let i = 0; i < argv.length; i++) {
  const a = argv[i]
  if (a === '--background' || a === '--bg') background = true
  else if (a === '--timeout-ms' || a === '--timeout') {
    const n = Number(argv[++i])
    if (!Number.isInteger(n) || n <= 0) { console.error('--timeout-ms 需要一个正整数'); process.exit(2) }
    timeoutMs = n
  } else if (a === '-h' || a === '--help') {
    console.log('用法: dsh-root [--background] [--timeout-ms 毫秒] "<命令>"')
    process.exit(0)
  } else parts.push(a)
}
const cmd = parts.join(' ').trim()
if (!cmd) { console.error('用法: dsh-root [--background] [--timeout-ms 毫秒] "<命令>"'); process.exit(2) }

const targets = []
if (typeof cfg.abstract === 'string' && cfg.abstract) targets.push({ path: '\0' + cfg.abstract })
if (Number.isInteger(cfg.tcpPort) && cfg.tcpPort > 0) targets.push({ host: '127.0.0.1', port: cfg.tcpPort })

const call = JSON.stringify({
  jsonrpc: '2.0', id: 1, method: 'tools/call',
  params: { name: 'root_exec', arguments: { cmd: cmd, timeout_ms: timeoutMs, background: background } },
})

function attempt (i) {
  if (i >= targets.length) { console.error('连不上 root exec 通道（App 未就绪或已停止）'); process.exit(4) }
  const t = targets[i]
  const sock = net.connect(t.port ? { host: t.host, port: t.port } : { path: t.path })
  let up = false
  let buf = ''
  const timer = setTimeout(function () { sock.destroy(new Error('connect timeout')) }, 3000)
  sock.once('connect', function () {
    up = true
    clearTimeout(timer)
    if (sock.setNoDelay) sock.setNoDelay(true)
    sock.write(JSON.stringify({ dshPhone: 1, token: String(cfg.token || '') }) + '\n')
    sock.write(call + '\n')
  })
  sock.on('data', function (d) {
    buf += d.toString('utf8')
    let k
    while ((k = buf.indexOf('\n')) >= 0) {
      const line = buf.slice(0, k)
      buf = buf.slice(k + 1)
      let m
      try { m = JSON.parse(line) } catch (e) { continue }
      if (!m || m.id !== 1) continue
      if (m.error) { console.error('root_exec 错误: ' + JSON.stringify(m.error)); sock.end(); process.exit(6) }
      const r = m.result || {}
      const text = r.content && r.content[0] && r.content[0].text
      if (typeof text !== 'string') { console.error('root_exec 返回格式异常'); sock.end(); process.exit(6) }
      process.stdout.write(text + '\n')
      sock.end()
      process.exit(r.isError ? 1 : 0)
    }
  })
  sock.on('error', function (e) {
    clearTimeout(timer)
    if (!up) { attempt(i + 1); return }
    console.error('连接错误 ' + (e.code || e.message))
    process.exit(5)
  })
  sock.on('close', function () { if (up) process.exit(0) })
}
attempt(0)
"""
}
