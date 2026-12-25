# StreamCast for Fire TV

Chromeで見ている動画配信（HLS / DASH / MP4）を、同じLAN内のFire TVで
映像だけ全画面再生するためのツールです。

- **Fire TVアプリ**: LAN内で再生URLを受け取り、ExoPlayer (Media3) で再生
- **Chrome拡張（汎用コア）**: 現在のタブが読み込んだ配信URL（.m3u8 / .mpd / .mp4 等）を
  検出して一覧表示し、クリックでFire TVへ送信
- **プラグイン（宣言的JSON）**: ネットワーク検出ではURLが得られないサイト
  （WebRTC再生など）向けのアダプタ。実行コードを含まないJSON形式で、
  ユーザーがインポートして使います
  （拡張本体にはサイト固有コードは含まれていません）。

## 免責・利用条件

- 本ツールは非公式ツールであり、各配信サービスとは一切関係ありません。
- 自分が視聴する権利のある配信を、個人的に視聴する用途を想定しています。
- 録画・再配布機能はありません。各サービスの利用規約に従って利用してください。
- 配信URLは配信ごとに変わり、有効期限がある場合があります。その場合は再送信してください。

> Disclaimer (English): Unofficial tool, not affiliated with any streaming service. For personal viewing of streams you are entitled to
> watch. No recording or redistribution features. Follow each service's terms.

## セットアップ

### 1. Fire TVアプリのインストール

1. Fire TVで「設定 → My Fire TV → 開発者オプション → 不明ソースからのアプリ」を許可
   （開発者オプションが見えない場合は「My Fire TV → バージョン情報」で
   デバイス名を7回選択）。
2. Amazon Appstoreから **Downloader** をインストール。
3. DownloaderでAPKのURLを入力してダウンロード → インストール。
   （APKはGitHub Releasesの `streamcast.apk` を想定。自分でビルドする場合は下記参照）
4. アプリを開くと待機画面に **IPアドレス:8765** が大きく表示されます。
   これをChrome拡張に入力します。

> 注意: 受け付けられるのはアプリが**前面で開いている間だけ**です。
> ホームに戻ったり別アプリを開くと受信できません。

### 2. Chrome拡張のインストール

1. `chrome://extensions` を開き、右上の「デベロッパーモード」をON。
2. 「パッケージ化されていない拡張機能を読み込む」で `chrome-extension/` フォルダを選択。
3. 拡張アイコンをクリックし、「自動検出」でFire TVを探す（LAN内をスキャンしてStreamCastアプリの応答を探します）か、IPアドレスを入力して「接続テスト」。
   「接続OK」と出れば準備完了です（IP・ポート・画質は保存されます）。

### 3. プラグインの追加（任意）

ネットワーク検出でURLが取れないサイト用です。例えばブラウザ再生がWebRTCの
サイトではm3u8がネットワークに現れません。その場合は、公開API経由でHLS URLを
取得するようなプラグインJSONを自分で用意してインポートします（形式は下記参照）。

1. 拡張ポップアップの「プラグイン管理」を開く（または拡張のオプション画面）。
2. プラグインJSONをファイル選択、または中身を貼り付けて「インポート」。
3. 接続先ホスト名が表示されるので、確認して「この内容で追加する」。
4. 対象サイトのタブでポップアップを開くと、プラグイン名の再生ボタンが表示されます。

プラグインはボタンを押したときだけ、宣言されたURLへアクセスします。
有効/無効の切り替えと削除もプラグイン管理画面でできます。

## 使い方

1. Fire TVでStreamCastアプリを開く（待機画面）。
2. Chromeで配信ページを開き、動画を再生する。
3. 拡張アイコンをクリック。検出された配信（HLS/DASH/MP4バッジ付き）から
   再生したいものをクリック。マスタープレイリスト（URLに `master` / `abr` /
   `index` を含むもの）があれば優先的に選ぶと画質自動切替が効きます。
   HLSマスター／DASHの候補には、プレイリストに書かれた画質情報
   （例: `1080p・6.0Mbps（4画質）`）が表示されます。候補にマウスを
   乗せると画質一覧が見えます。解像度が書かれていないプレイリスト
   （メディアプレイリスト単体など）には表示されません。
4. プラグイン対応サイトでは、プラグインの「FireTVで再生」ボタンでワンクリック再生。
   画質（自動/1080p/360p/144p）を選んでから送信できます。
5. URLを直接貼り付けて再生することもできます。
6. 停止はポップアップの「FireTVを停止」、またはリモコンの戻るボタン。

### リモコン操作

| ボタン | 動作 |
|---|---|
| 左 / 右 | 10秒戻る / 進む（長押しで30秒→60秒刻みに加速。VOD向け、ライブはシーク可能範囲内。シークできないライブではその旨表示） |
| 早送りキー / 右長押し | LIVEに戻る（ライブ配信で遅れているとき） |
| 上 / 下 | 画質切替（自動⇔各画質固定を循環。プラグイン経由など画質マップがある場合はURL切替） |
| 決定 | 一時停止 / 再開 |
| メニュー / 情報 | 情報オーバーレイ＋シークバー表示切替（タイトル・画質・解像度、現在位置／バッファ済み範囲） |
| 戻る | オーバーレイ／シークバー表示中はそれを消す。それ以外は再生停止して待機画面へ（もう一度で終了） |

シーク操作・一時停止・メニューキーで画面下部にシークバーが表示され、数秒で消えます（VODは現在位置／全体時間、DVRライブは遅れ時間、シークできないライブは「LIVE」表示のみ）。

再生エラー時は自動で数回再接続を試みます。ライブ配信のプレイリスト窓が
短い（数秒）場合に備え、バッファは大きめに取ってあります。

## プラグイン形式

プラグインは実行コードを含まない宣言的JSONです（MV3ではリモートコードや
evalが禁止されているためでもあり、監査しやすくするためでもあります）。

```json
{
  "id": "example",
  "name": "Example",
  "version": "1.0.0",
  "match": [{ "pattern": "https://example.com/watch/{video_id}" }],
  "resolve": {
    "steps": [
      {
        "fetch": "https://example.com/api/video/status?id={{video_id}}",
        "save": { "stream_id": "$.stream_id", "is_live": "$.is_live", "title": "$.title" },
        "require": { "is_live": true },
        "error": "配信中ではありません"
      },
      {
        "fetch": "https://example.com/api/video/streams?id={{stream_id}}",
        "save": { "list": "$.streaming_url_list" }
      }
    ],
    "streams": {
      "from": "{{list}}",
      "urlField": "url",
      "labelField": "label",
      "labelBySuffix": { "_abr": "abr", "_ss": "1080", "_mm": "360", "_ll": "144" }
    }
  }
}
```

- `match[].pattern`: タブURLとの照合パターン。`{name}` はパス1セグメントを
  キャプチャして変数 `name` に入ります。`{name...}` は残り全部、`*` は任意一致。
- `resolve.steps[]`: 順に `fetch` するURL。`{{変数}}` が置換されます（URLエンコード済み）。
  `save` はレスポンスJSONからJSONPath-lite（`$.a.b`、`$.a[0].b`）で値を保存。
  `title` という名前で保存すると再生タイトルになります。
  `require` は保存済み変数の期待値チェックで、不一致なら `error` を表示して中断。
- `resolve.streams`: `from` は保存済みリスト変数 `{{list}}`。
  各要素の `urlField`（既定 `url`）からURLを取り、`labelBySuffix`（URLに含まれる
  文字列 → 画質ラベル）でラベル付けします。該当しなければ `labelField` の値、
  それもなければ `abr` になります。ラベルはFire TV側の画質切替（リモコン上下）に使われます。

他のサイト用アダプタも、この形式で書いてインポートすれば使えます。

## 権限とプライバシー

Chrome拡張は汎用検出のため `<all_urls>` のホスト権限を使います。
やっていることは、タブが読み込んだリクエストURLとContent-Typeを見て
配信URL候補をタブごとにメモリ（セッションストレージ）へ記録するだけです。
ブロックや改変はしません。記録はブラウザを閉じると消えます。
外部へ送信されるのは、ユーザーがクリックしたときにFire TV（LAN内）へ送る
再生URLと、プラグイン実行時にプラグイン宣言URLへ行く取得リクエストだけです。
なおポップアップを開くと、画質表示のために検出済みHLS/DASH候補の
プレイリスト／マニフェスト自体を取得します（認証情報は付けません）。

Fire TVアプリはポート8765でHTTPサーバーを開きます（認証なし）。
同じLAN内の誰でも再生指示を送れる点に注意してください。家庭内LANでの利用を想定しています。

## トラブルシューティング

- **接続テストが失敗する**: Fire TVとPCが同じLANか、StreamCastアプリが
  前面で開いているか、IPアドレスが待機画面の表示と合っているか確認。
  VPNやゲストWi-Fi（端末間通信が遮断される）では届きません。
- **検出リストが空**: 動画を実際に再生してからポップアップを開き直してください。
  ページ再読み込みで検出リストはリセットされます。WebRTC再生のサイトでは
  検出できないため、プラグインを使ってください。
- **再生が途切れる**: 画質を360pに下げる、Fire TVを5GHz Wi-Fiや有線にする。
  ライブHLSはプレイリスト窓が短く、1080pは回線の揺れに弱い場合があります。
- **再生できない / エラー表示**: 配信終了やURL期限切れの可能性があります。
  ページを再読み込みして、もう一度送信してください。
- **音だけ / 映像だけ**: サイト側が音声・映像を分離配信している場合、
  検出リストの別候補（映像側のマスタープレイリスト）を選んでください。

## ビルド

必要なもの: JDK 17、Android SDK（platform 34 / build-tools 34）。

```sh
cd android-app
./gradlew assembleDebug
# app/build/outputs/apk/debug/app-debug.apk
```

Chrome拡張はビルド不要です（`chrome-extension/` をそのまま読み込み）。
プラグインエンジンのテスト:

```sh
node tests/plugin-engine.test.js
```

## ライセンス

本プロジェクトのコードは MIT License（`LICENSE` 参照）。
Androidアプリは [AndroidX Media3](https://github.com/androidx/media)
（Apache License 2.0）を利用しています。

```
NOTICE: This product includes software developed by the Android Open Source
Project (AndroidX Media3, Apache License 2.0).
```
