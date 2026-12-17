#!/usr/bin/env python3
"""使い捨てのAndroid Emulatorで、FocusDPCの登録・制限・解除を検証します。"""

import argparse
import base64
import json
from pathlib import Path
import re
import subprocess
import sys


PACKAGE = "io.github.focusdpc"
ADMIN = f"{PACKAGE}/.MyDeviceAdminReceiver"
TEST_PACKAGE = f"{PACKAGE}.test"
RUNNER = f"{TEST_PACKAGE}/{PACKAGE}.PolicyInstrumentation"
PROJECT = Path(__file__).resolve().parent.parent


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--serial", default="emulator-5554", help="ADBのエミュレータ識別子")
    parser.add_argument("--fixture", type=Path, help="新規アプリ停止も検証する場合に指定するテスト専用APK")
    parser.add_argument("--offline-dns", action="store_true",
                        help="使い捨てのオフラインAVDでDNS連動と復帰失敗を検証")
    args = parser.parse_args()

    # 実機を誤ってDevice Ownerにしないため、シリアルと端末情報の両方を確認します。
    if not args.serial.startswith("emulator-"):
        parser.error("実機には実行できません。emulator-で始まるシリアルを指定してください。")

    def adb(*command: str, require_success: bool = True) -> str:
        result = subprocess.run(
            ["adb", "-s", args.serial, *command],
            capture_output=True, text=True, timeout=180, check=False,
        )
        output = result.stdout + result.stderr
        if require_success and result.returncode != 0:
            raise RuntimeError(f"ADBの実行に失敗: {' '.join(command)}\n{output}")
        return output

    def run_scenario(name: str) -> None:
        output = adb("shell", "am", "instrument", "-w", "-e", "scenario", name, RUNNER)
        print(output, flush=True)
        # am instrumentはテスト失敗でも終了コード0の場合があるため、成功マーカーも確認します。
        if f"FOCUSDPC_TEST_PASS: {name}" not in output:
            raise RuntimeError(f"テストに失敗: {name}")

    def maintenance(method: str, *extra: str, expected_error: str = "") -> dict:
        output = adb("shell", "content", "call", "--user", "0", "--uri",
                     "content://io.github.focusdpc.maintenance", "--method", method, *extra)
        match = re.search(r"payload=([A-Za-z0-9+/=]+)", output)
        if not match:
            raise RuntimeError(f"一時許可の応答が不正: {output}")
        result = json.loads(base64.b64decode(match.group(1)))
        if expected_error:
            if result["success"] or result["code"] != expected_error:
                raise RuntimeError(f"想定外の応答: {result}")
        elif not result["success"]:
            raise RuntimeError(f"一時許可APIの失敗: {result}")
        print(f"maintenance {method}: {result}", flush=True)
        return result

    dns_changed = False

    def set_dns_fixture():
        nonlocal dns_changed
        dns_changed = True
        run_scenario("fixture_dns")

    def check_pause(response):
        mode = adb("shell", "settings", "get", "global", "private_dns_mode").strip()
        if not response["dnsPaused"] or mode != "opportunistic":
            raise RuntimeError("DNSの連動解除を確認できません")

    owner_registered = False
    fixture = "io.github.focusdpc.fixture"
    fixture_installed = False
    tests_installed = False
    test_failure = None
    try:
        hardware = adb("shell", "getprop", "ro.hardware").strip()
        if hardware not in {"ranchu", "goldfish"}:
            raise RuntimeError(f"Android Emulatorとして確認できません: {hardware}")
        if adb("shell", "getprop", "sys.boot_completed").strip() != "1":
            raise RuntimeError("エミュレータの起動が完了していません。")
        if "Device Owner" in adb("shell", "dumpsys", "device_policy"):
            raise RuntimeError("既にDevice Ownerがあります。新しいテスト用AVDを使用してください。")

        app_apk = PROJECT / "app/build/outputs/apk/debug/app-debug.apk"
        test_apk = PROJECT / "app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
        for apk in (app_apk, test_apk):
            if not apk.is_file():
                raise RuntimeError("先に ./gradlew assembleDebug assembleDebugAndroidTest を実行してください。")
            print(adb("install", "-t", "-r", str(apk)), flush=True)
            if apk == test_apk:
                tests_installed = True

        run_scenario("hostname_validation")
        run_scenario("non_owner")
        enrollment = adb("shell", "dpm", "set-device-owner", "--user", "0", ADMIN)
        print(enrollment, flush=True)
        if "Success" not in enrollment:
            raise RuntimeError("Device Ownerに登録できませんでした。")
        owner_registered = True

        run_scenario("owner_apply")
        run_scenario("owner_repeat")
        run_scenario("owner_maintenance")
        if args.offline_dns:
            if adb("shell", "settings", "get", "global", "private_dns_mode").strip() not in {
                    "opportunistic", "null"}:
                raise RuntimeError("テスト用AVDのPrivate DNSを自動にしてください")
            if adb("shell", "settings", "get", "global", "private_dns_specifier").strip() != "null":
                raise RuntimeError("既存のDNSホスト名があります。新規AVDを使用してください")
            set_dns_fixture()
        if args.fixture:
            if adb("shell", "pm", "list", "packages", fixture).strip():
                raise RuntimeError("既存のテスト用パッケージを検出しました")
            run_scenario("phone_open")
            print(adb("install", "-t", "-r", str(test_apk)), flush=True)
            print(adb("install", "-t", str(args.fixture)), flush=True)
            fixture_installed = True
            status = maintenance("status")
            if status["code"] != "PHONE_OPEN" or status["suspended"] != [fixture]:
                raise RuntimeError("新規アプリの利用停止を確認できません")
            if args.offline_dns:
                check_pause(status)
                # 外部で元の設定に戻った場合。実サーバーへの接続成功とは区別します。
                set_dns_fixture()
            maintenance("close")
            run_scenario("phone_closed")
            maintenance("restore", "--arg", fixture)
            run_scenario("phone_restored")
        result = maintenance("open")
        if result["code"] != "OPENED" or not 0 < result["remainingSeconds"] <= 1800:
            raise RuntimeError("30分の一時許可を開始できませんでした。")
        # 許可中のAPK追加・上書き更新と、FocusDPC自身の更新後にも期限が残ることを確認します。
        print(adb("install", "-t", "-r", str(test_apk)), flush=True)
        print(adb("install", "-t", "-r", str(app_apk)), flush=True)
        current = maintenance("status")
        if current["code"] != "OPEN" or current["remainingSeconds"] > result["remainingSeconds"]:
            raise RuntimeError("本体更新により許可期限が延長／消失しました。")
        if maintenance("open")["remainingSeconds"] > current["remainingSeconds"]:
            raise RuntimeError("再実行で許可期限が延長されました。")
        if args.offline_dns:
            check_pause(current)
            # オフラインなのでTLS検証は失敗するが、先にインストールは禁止される。
            maintenance("close", expected_error="DNS_RESTORE_FAILED")
            denied = adb("install", "-t", "-r", str(test_apk), require_success=False)
            if "User restriction" not in denied and "INSTALL_FAILED_USER_RESTRICTED" not in denied:
                raise RuntimeError("DNS復帰失敗後にインストールが禁止されませんでした")
            set_dns_fixture()
        if maintenance("close")["code"] != "BLOCKED":
            raise RuntimeError("PCから禁止へ戻せませんでした。")
        denied = adb("install", "-t", "-r", str(test_apk), require_success=False)
        if "User restriction" not in denied and "INSTALL_FAILED_USER_RESTRICTED" not in denied:
            raise RuntimeError(f"禁止中のADB更新が想定した理由で拒否されませんでした: {denied}")
        run_scenario("owner_clear")
        run_scenario("owner_dns_failure")
        run_scenario("owner_clear")
    except Exception as exception:
        test_failure = exception
    finally:
        # このスクリプトが登録したOwnerだけを解除します。既存Ownerには触りません。
        if owner_registered:
            if dns_changed and test_failure:
                try:
                    set_dns_fixture()
                    maintenance("close")
                except Exception as exception:
                    test_failure = test_failure or exception
            try:
                run_scenario("owner_clear")
            except Exception as exception:
                test_failure = test_failure or exception
            try:
                removal = adb("shell", "dpm", "remove-active-admin", "--user", "0", ADMIN)
                print(removal, flush=True)
                if "Success" not in removal:
                    raise RuntimeError("Device Owner解除に失敗しました。READMEの解除手順を確認してください。")
                if dns_changed:
                    adb("shell", "settings", "put", "global", "private_dns_mode", "opportunistic")
                    adb("shell", "settings", "delete", "global", "private_dns_specifier")
                run_scenario("non_owner")
            except Exception as exception:
                test_failure = test_failure or exception
        if fixture_installed:
            print(adb("uninstall", fixture, require_success=False), flush=True)
        if tests_installed:
            print(adb("uninstall", TEST_PACKAGE, require_success=False), flush=True)

    if test_failure:
        print(f"検証失敗: {test_failure}", file=sys.stderr)
        return 1
    print("すべての検証に成功しました。Device Ownerは解除済みです。", flush=True)
    print("FocusDPC本体は残しています。手動で起動して未登録状態を確認できます。", flush=True)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
