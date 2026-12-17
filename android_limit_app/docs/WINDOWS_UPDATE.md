# FocusDPC を Windows から一括更新する

FocusDPC 0.1.3-beta 以降の PC 一時許可に対応した、Device Owner 登録済みの実機用です。Windows 10／11 のコマンドプロンプトと標準の Windows PowerShell 5.1 を使用します。Android Studio の起動は不要です。

## 使い方

1. 前回の APK と同じ署名鍵がある Windows アカウントにサインインします。Git for Windows、JDK 17 または互換性のある Android Studio 付属 JBR、Android SDK Platform 36、Build Tools 36.0.0、Platform-Tools が必要です。管理者としての実行は不要です。
2. スマホの一時許可を終了し、通常の制限状態に戻します。PCの一時許可でNextDNSが解除中の場合は、先に BlockInstall.cmd または UpdateFocusDPC.bat /close で復帰してください。対象のスマホだけを USB 接続してロックを解除し、この PC の USB デバッグを許可します。
3. 任意のフォルダで **UpdateFocusDPC.bat** をダブルクリックします。バッチ単体で動きます。GitHub の認証が表示された場合は entya314/android_limit_app_ai にアクセスできるアカウントでサインインします。初回は Gradle 等の取得にも時間がかかります。
4. 現在の Private DNS が NextDNS ならそのホスト名を使用します。取得できない場合だけ、自分のホスト名全体を入力します。空欄で中止できます。NextDNS のパスワードや API キーは不要です。
5. 「更新完了」が出るまで USB を抜かないでください。スマホで FocusDPC を開き、「状態を更新」で Device Owner と各制限を確認します。

コマンドプロンプトで実行する場合はバッチを保存したフォルダで以下を実行します。

```bat
UpdateFocusDPC.bat
```

## 処理内容

GitHub の main を毎回一時フォルダへ取得し、そのコードをビルドします。PC の作業中のプロジェクトは更新せず、未公開の編集内容は取り込みません。NextDNS のホスト名は一時コピーの PolicyConfig.kt に設定します。バッチから GitHub へ書き込む処理はありません。

接続端末を USB の1台に限定し、端末の APK と新しい APK のアプリ ID、署名証明書、バージョンコードを比較します。署名が異なる場合やダウングレードは中止します。APK が同一ならインストールを省略します。更新時はビルド後に PC 枠を開き、adb install -t -r でデータを保持して上書きします。0.1.5-beta 以降のスマホでは、この PC 枠で NextDNS も一時解除します。旧版から初めて更新するときは旧版の動作でインストール禁止だけを解除します。更新後はインストール禁止への復帰を確認し、端末から読み戻した APK の SHA-256 を照合します。一時フォルダは終了時に削除します。

## 途中で止まった場合

- 署名が違う場合はアンインストールや Device Owner 解除をせず、以前の署名鍵を確認してください。通常のデバッグ署名鍵は %USERPROFILE%\.android\debug.keystore にあります。
- 標準以外の場所にインストールした場合は ANDROID_HOME を SDK の場所、JAVA_HOME を JDK の場所に設定します。標準の SDK は %LOCALAPPDATA%\Android\Sdk、JBR は %ProgramFiles%\Android\Android Studio\jbr です。
- DNS_RESTORE_FAILED が出た場合、インストールは禁止に戻っていますが NextDNS の復帰は未完了です。通信を確認して次のコマンドで再試行してください。
- 上書き失敗時もインストール禁止への復帰を試みます。USB 切断や強制終了で復帰を確認できない場合は対象端末だけを再接続し、次のコマンドで禁止に戻してください。PC 枠の自動終了は通常30分です。

```bat
UpdateFocusDPC.bat /close
```

PC 一時許可に対応していない旧版からの移行は [PC メンテナンス手順](PC_MAINTENANCE.md) を参照してください。
