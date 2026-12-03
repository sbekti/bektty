import asyncio
import subprocess

async def relay(reader, writer):
    try:
        while payload := await reader.read(65536):
            writer.write(payload)
            await writer.drain()
    except (ConnectionError, OSError):
        pass
    finally:
        writer.close()

active = set()
blocked = False
relayed = 0

async def proxy(reader, writer):
    global relayed
    if blocked:
        writer.close()
        return
    remote_reader, remote_writer = await asyncio.open_connection("127.0.0.1", 12022)
    relayed += 1
    active.add((writer, remote_writer))
    try:
        await asyncio.gather(relay(reader, remote_writer), relay(remote_reader, writer))
    finally:
        active.discard((writer, remote_writer))

async def main():
    global blocked
    server = await asyncio.start_server(proxy, "127.0.0.1", 12023)
    password = subprocess.check_output(["docker", "exec", "android-terminal-fixture", "printenv", "TERMINAL_TEST_PASSWORD"], text=True).strip()
    fingerprint = subprocess.check_output(["docker", "exec", "android-terminal-fixture", "ssh-keygen",
        "-lf", "/etc/ssh/ssh_host_ed25519_key.pub"], text=True).split()[1]
    async with server:
        process = await asyncio.create_subprocess_exec(
            "scripts/emulator", "adb", "shell", "am", "instrument", "-w", "-r",
            "-e", "transport", "et", "-e", "password", password, "-e", "fingerprint", fingerprint,
            "-e", "etPort", "12023", "-e", "interrupt", "true",
            "com.bekti.terminal.debug.test/com.bekti.terminal.FixtureInstrumentation",
            stdout=asyncio.subprocess.PIPE)
        dropped = False
        result = False
        while line := await asyncio.wait_for(process.stdout.readline(), timeout=100):
            text = line.decode().strip()
            print(text, flush=True)
            if "Ready to interrupt ET" in text and not dropped:
                assert active, "No established ET socket"
                blocked = dropped = True
                for client, remote in tuple(active):
                    client.close()
                    remote.close()
                await asyncio.sleep(3)
                blocked = False
            if "INSTRUMENTATION_CODE: -1" in text:
                result = True
        await process.wait()
        assert dropped and result and relayed >= 3, "ET did not recover the same connection after the proxy interruption"
        print("An established ET socket was interrupted and the original tmux client continued.")

asyncio.run(main())
