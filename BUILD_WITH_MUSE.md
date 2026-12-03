# もちの巣 ビルド手順書（Muse 向け）

この文書は、ユーザーの Muse が読んで、そのまま実行するための手順書です。
ユーザーが「このキットで『もちの巣』をビルドして」と頼んだら、以下を実行してください。

## これは何か

- 「もちの巣」は、muse.ai 専用の小さな Android ブラウザアプリです。
- タブが3つあり、タブごとに別の Muse アカウントで同時ログインできます
  （タブごとに別プロセス＋ WebView のデータ領域を分離しているため混ざりません）。
- 外部のリンクは端末の Chrome で開き、ファイルのアップロードにも対応しています。
- アプリ本体は約0.13MB。ブラウザの心臓部は Android 標準の WebView を借ります。
- Meta 公式アプリではありません。個人制作の非公式ツールです。

## 前提

- Linux 環境（あなたの作業用コンピュータ）で、インターネット接続と数GBの空き容量があること。
- ユーザーの Android 端末は Android 8.0 以降（minSdk 26 / targetSdk 34）。

## 手順

### 1. JDK 17 を用意する

- Temurin JDK 17 を https://adoptium.net/ から取得し、`~/workspace/tools/jdk/` 以下に展開してください。
  （apt での導入が不安定な環境では、公式 tar.gz の展開が確実です）

### 2. Android SDK の最小セットを用意する

- `~/workspace/tools/android-sdk/` に、次を配置してください。
  - `platforms/android-34/`（Android SDK Platform 34）
  - `build-tools/34.0.0/`（Android SDK Build-Tools 34.0.0）
- 取得元は Google 公式 https://dl.google.com/android/repository/ です。
  sdkmanager が使える環境では `sdkmanager "platforms;android-34" "build-tools;34.0.0"` で構いません。
  使えない環境では、リポジトリの XML が指す zip を直接ダウンロードして展開してください。

### 3. ソースを置く

- このキットの `app/` フォルダを、そのままビルド場所にしてください
  （`BaseTabActivity.java`、`Tab1〜3Activity.java`、`AndroidManifest.xml`、`res/`、`build.sh`）。

### 4. ビルドする

```bash
cd app
chmod +x build.sh
./build.sh
```

- 署名鍵（`personal.keystore`）は初回ビルド時にその場で自動生成されます。
  **この鍵はビルドした人のもの**です。他人の鍵で署名した APK は配らないでください。
  更新版を出すときは同じ鍵が必要なので、鍵ファイルはユーザーの環境に保管してください。
- 成功すると `app/out/mochinosu.apk` ができます。`aapt2 dump badging` の出力で
  `package: name='jp.kinako.mochinosu' versionName='1.0'` と出れば正常です。

### 5. ユーザーに渡す

- APK をユーザーがスマホで開ける形（ダウンロードリンク等）で渡し、
  「提供元不明アプリのインストール許可が必要な場合がある」ことを伝えてください。
- インストール後、ユーザーが各タブで自分の Muse アカウントにログインすれば使えます。
  ログイン情報は端末内のアプリ専用領域にのみ保存され、外部に送信されません。

## 困ったら

- `javac` の文字コードエラー → build.sh は `-encoding UTF-8` を付けています。再確認してください。
- `aapt2` や `d8` が見つからない → SDK の配置（手順2）と build-tools のバージョンを確認してください。
- リンカや SDK 部品が VM 入れ替えで消えている → 手順1・2をやり直してください。
