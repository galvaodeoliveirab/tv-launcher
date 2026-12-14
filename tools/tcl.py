#!/usr/bin/env python3
"""Measure, update or restore this project's launcher on a connected Android TV."""
import argparse
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
import statistics
import subprocess
import sys
import tempfile
import time

ROOT = Path(__file__).resolve().parents[1]
SDK = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or
           Path.home() / "Library/Android/sdk")
ADB = SDK / "platform-tools/adb"
PACKAGE = "io.freemytv"
PROCESS = PACKAGE + ":home"
APK = ROOT / "TVLauncher.apk"


def run(*args, timeout=30):
    result = subprocess.run([str(arg) for arg in args], capture_output=True, text=True,
                            timeout=timeout, errors="replace")
    if result.returncode:
        raise RuntimeError((result.stderr or result.stdout).strip()[:300] or "Falha no comando local.")
    return result.stdout.strip()


def digest(path):
    return hashlib.sha256(path.read_bytes()).hexdigest()


def apk_info(path):
    versions = [p for p in (SDK / "build-tools").iterdir() if re.fullmatch(r"\d+\.\d+\.\d+", p.name)]
    if not versions:
        raise RuntimeError("Ferramentas do Android SDK indisponíveis.")
    tools = max(versions, key=lambda p: tuple(map(int, p.name.split("."))))
    if not os.environ.get("JAVA_HOME"):
        java = sorted(Path.home().glob("Library/Java/jdk-17*/Contents/Home/bin/java"))
        if java:
            os.environ["JAVA_HOME"] = str(java[-1].parents[1])
    summary = run(tools / "aapt", "dump", "badging", path)
    pkg = re.search(r"^package: name='([^']+)' versionCode='(\d+)'", summary)
    certs = re.findall(r"^Signer #\d+ certificate SHA-256 digest: ([0-9a-fA-F]{64})$",
                       run(tools / "apksigner", "verify", "--print-certs", path), re.M)
    if not pkg or pkg[1] != PACKAGE or len(certs) != 1:
        raise RuntimeError("Pacote ou assinatura inesperada. Nenhuma instalação realizada.")
    return pkg[2], certs[0].lower()


def frames(text):
    """Read only HomeActivity's valid frame samples. Ignore other processes and windows."""
    home = False
    profile = False
    fields = []
    samples = {}
    for line in text.splitlines():
        if line.lstrip().startswith("Window:") or line.lstrip().startswith("Window name:"):
            home = PACKAGE in line and "HomeActivity" in line
            profile = False
        elif line.strip() == "---PROFILEDATA---":
            profile = not profile
            fields = []
        elif home and profile:
            row = line.strip().rstrip(",").split(",")
            if row[0] == "Flags":
                fields = row
                continue
            if not fields:
                continue
            try:
                data = dict(zip(fields, row))
                start = int(data["IntendedVsync"])
                finish = int(data["FrameCompleted"])
                if int(data["Flags"]) == 0 and 0 < start < finish < 2**63 - 1:
                    samples[start] = (finish - start) / 1_000_000
            except (KeyError, ValueError):
                continue
    return samples


def summarize(before, after):
    cutoff = max(before, default=0)
    times = sorted(ms for stamp, ms in after.items() if stamp > cutoff)
    if len(times) < 20:
        raise RuntimeError("Poucos quadros disponíveis. Deixe o launcher visível e navegue com o controle.")
    return {"amostras": len(times), "mediana_ms": round(statistics.median(times), 2),
            "p95_ms": round(times[math.ceil(0.95 * len(times)) - 1], 2),
            "acima_33_ms": sum(t > 1000 / 30 for t in times)}


class TV:
    def __init__(self, serial):
        if not re.fullmatch(r"[a-zA-Z0-9.:-]+", serial):
            raise RuntimeError("Endereço de TV inválido.")
        self.serial = serial
        self.folder = ROOT / "backups" / ("tcl-" + serial.replace(":", "-"))
        self.folder.mkdir(mode=0o700, parents=True, exist_ok=True)

    def adb(self, *args, **kwargs):
        return run(ADB, "-s", self.serial, *args, **kwargs)

    def check(self):
        if self.adb("get-state") != "device":
            raise RuntimeError("A TV precisa estar conectada e autorizada no ADB.")
        brand = self.adb("shell", "getprop", "ro.product.brand")
        product = self.adb("shell", "getprop", "ro.product.name")
        model = self.adb("shell", "getprop", "ro.product.model")
        if "tcl" not in brand.lower() and (product, model.replace(" ", "_")) != ("G08_4K_GB", "Smart_TV_Pro"):
            raise RuntimeError("Aparelho diferente da TCL esperada.")
        version = self.adb("shell", "getprop", "ro.build.version.release")
        print(f"{brand} {model} · Android {version}")
        paths = self.adb("shell", "pm", "path", PACKAGE).splitlines()
        if len(paths) != 1 or not paths[0].startswith("package:/") or not paths[0].endswith(".apk"):
            raise RuntimeError("TV Launcher ausente ou com instalação dividida. Operação interrompida.")
        return paths[0][8:]

    def measure(self):
        def snapshot():
            # Some firmware only accepts the package name. Both outputs are filtered by HomeActivity.
            for target in (PROCESS, PACKAGE):
                samples = frames(self.adb("shell", "dumpsys", "gfxinfo", target, "framestats"))
                if samples:
                    return samples
            return {}
        input("Na TV, abra a tela inicial. Pressione Enter no Mac para iniciar a medição. ")
        before = snapshot()
        print("Por 15 segundos, alterne entre Filmes e Séries e percorra os cartões com as setas.", flush=True)
        time.sleep(15)
        after = snapshot()
        if not after:
            raise RuntimeError("A TCL não forneceu estatísticas da tela inicial. Não foi possível medir.")
        return summarize(before, after)

    def replace(self, restore=False):
        remote = self.check()
        previous = self.folder / "anterior.apk"
        target = previous if restore else APK
        if not target.is_file():
            raise RuntimeError("Não encontrei o APK necessário para esta operação.")
        with tempfile.TemporaryDirectory(dir=self.folder) as work:
            current = Path(work) / "atual.apk"
            self.adb("pull", remote, current, timeout=60)
            if digest(current) == digest(target):
                print("A TV já está com esta versão.")
                return False
            if apk_info(current) != apk_info(target):
                raise RuntimeError("Assinatura ou código de versão diferente. A instalação foi interrompida.")
            if not restore:
                if previous.exists() and digest(previous) != digest(current):
                    raise RuntimeError("Já existe uma cópia anterior diferente. Ela foi preservada.")
                if not previous.exists():
                    shutil.copyfile(current, previous)
                    if digest(previous) != digest(current):
                        raise RuntimeError("Falha ao conferir a cópia da versão anterior.")
            print("Atualizando o launcher. A tela inicial pode fechar por alguns instantes.", flush=True)
            result = self.adb("install", "-r", target, timeout=150)
            if "Success" not in result.splitlines():
                raise RuntimeError("O Android não confirmou a instalação. " + result[:160])
            installed = Path(work) / "conferencia.apk"
            self.adb("pull", self.check(), installed, timeout=60)
            if digest(installed) != digest(target):
                raise RuntimeError("O conteúdo instalado não corresponde ao APK selecionado.")
            print("APK instalado e conferido. Pressione Início no controle da TV.")
            return True


def main():
    os.umask(0o077)
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("verificar", "medir", "testar", "voltar"), nargs="?", default="verificar")
    parser.add_argument("--tv", required=True, help="IP:porta já conectado ao ADB")
    args = parser.parse_args()
    tv = TV(args.tv)
    if args.action == "voltar":
        tv.replace(restore=True)
        return
    tv.check()
    if args.action == "verificar":
        print("Conexão e pacote confirmados. Nenhuma alteração na TV.")
        return
    if args.action == "medir":
        print(tv.measure())
        return
    print("O teste mede a versão atual, salva o APK da TV, instala a atualização e mede novamente.")
    report = {}
    for name in ("antes", "depois"):
        if name == "depois" and not tv.replace():
            print("Sem troca de versão. Use medir para coletar uma nova amostra.")
            return
        try:
            report[name] = tv.measure()
        except RuntimeError as e:
            print(e)
            report[name] = None
        print(name, report[name])
        path = tv.folder / "medicao.json"
        if name == "antes" and path.exists():
            path.rename(tv.folder / ("medicao-" + str(time.time_ns()) + ".json"))
        path.write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        if name == "antes" and report[name] is None:
            if input("Sem medição inicial. Deseja mesmo assim instalar a atualização? [s/N] ").strip().lower() not in ("s", "sim"):
                print("Teste interrompido antes da instalação.")
                return
    if all(report.values()):
        print("Medição concluída. Compare as mesmas ações e repita para confirmar os resultados.")
    else:
        print("Teste encerrado sem dados suficientes para comparar o desempenho.")


if __name__ == "__main__":
    try:
        main()
    except (OSError, RuntimeError, subprocess.TimeoutExpired, EOFError, KeyboardInterrupt) as e:
        sys.exit(str(e) or "Operação interrompida.")
