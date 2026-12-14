# QCY ANC タイル

QCY MeloBuds 系イヤホンのノイズコントロールを、Android の通知パネル（クイック設定）のタイルから切り替える個人用アプリです。
**「ノーマル」「ANC」「外音取り込み」の 3 つのタイル**を置き、押したモードに直接切り替えます（今のモードのタイルが点灯）。
1 つのタイルで順に切り替えたい人向けに「ANC 順に切替」タイルもあります。QCY 公式アプリを開く必要はありません。

- 対応: Android 8.0 以上、QCY の BLE 制御に対応したイヤホン
  - **標準方式**（サービス `A001`）: MeloBuds N60 / N70 / MeloBuds Pro など（Wuqi チップ系）
    - **MeloBuds N60（vendor `0x5d47`）は実機で動作確認済み**
  - **JieLi 方式**（サービス `A002`）: MeloBuds N50 など
  - どちらの方式かは接続時に自動判別します
- 非公式アプリです。QCY とは関係ありません。

## ビルド方法

### A. Android Studio（いちばん簡単）
1. このフォルダ（`qcy-anc-tile`）を Android Studio で開く
2. スマホを USB でつなぐ（開発者オプションの USB デバッグを ON）
3. ▶ Run

### B. GitHub Actions（PC に何も入れずに APK を作る）
1. このフォルダを自分の GitHub リポジトリ（非公開で OK）に push
2. Actions タブの「Build APK」が自動で走る（2〜4 分）
3. ビルドが終わると、リポジトリの **Releases → 最新ビルド** に `qcy-anc-tile.apk` が置かれる
   （URL は常に `https://github.com/<ユーザー名>/qcy-anc-tile/releases/latest`）
4. スマホのブラウザで GitHub にログインした状態でその URL を開き、`qcy-anc-tile.apk` をタップしてインストール
   （「提供元不明のアプリ」の許可が必要）

## 初回設定
1. アプリ「QCY ANC タイル」を開く
2. 「Bluetooth の権限を許可」
3. イヤホンをケースから出して装着し、「イヤホンを探す」→ 一覧から自分のイヤホンをタップ
4. 「＋ノーマル」「＋ANC」「＋外音取り込み」で 3 つのタイルを追加（Android 13 以上）
   または通知パネルの編集（鉛筆）からドラッグして追加
5. 動作確認ボタンで ノーマル / ANC / 外音取り込み が切り替わるか確認

あとは通知パネルのタイルをタップするだけです。タイル長押しでこの設定画面が開きます。

## 動作の仕組み
- タイルを押すと BLE で接続し、まず現在のモードを読み取ってから、押したモードを送ります
  （イヤホン本体の長押しでモードを変えていても、タイルの点灯は実際の状態に合わせて更新されます）
- 切替中に別のタイルを押すと、最後に押したモードが目標になります。「順に切替」タイルは連打で目標がさらに先に進みます。イヤホンは前の変更の「適用完了」（外音取り込みで約 3 秒）まで次の変更を受け付けないため、完了を待ってから次を送ります
- 切替後 30 秒は接続を保持し、それ以降は自動で切断します（電池への影響を抑えるため）
- 通信中だけ「イヤホンと通信中」という目立たない通知が出ます（Android の仕様上必要）
- ANC と外音取り込みで送る値は、イヤホンや公式アプリで設定されている値を読み取れたら自動で覚えます
  - 初期値: ANC = アダプティブ `01 05 00`（拒否された場合は `01 01 00` で再試行）、外音取り込み = `03 01 04`

## うまく動かないとき
- 設定画面下部の **通信ログ** に送受信のバイト列が出ます。これがあれば型番固有の値を調整できます
- 「イヤホンが見つかりません」: ケースから出して装着した状態で再試行。QCY 公式アプリが接続を掴んでいる場合は公式アプリを終了
- 「未対応の機種です」: ログに表示されたサービス一覧を確認（`7033` しかない機種は未対応）

## プロトコル
有志による公開解析を参考にしています（コードの流用はなく、仕様のみ参照）。
- [BrunoAssis/qcyx](https://github.com/BrunoAssis/qcyx) — 標準方式のフレーム形式・ANC 値（MeloBuds Pro）
- [ca-za/N70-RE](https://github.com/ca-za/N70-RE) — MeloBuds N70 の GATT 構成・ANC 値
- [victormrreis/qcy-melobuds-n50-protocol](https://github.com/victormrreis/qcy-melobuds-n50-protocol) — JieLi RCSP 方式（N50）
- [hui1601/QuickyAndroid](https://github.com/hui1601/QuickyAndroid) — 方式の判別、JieLi の初期化手順

| | 標準方式 | JieLi 方式 |
|---|---|---|
| Service / Write / Notify | `A001` / `1001` / `1002` | `A002` / `0001` / `0002` |
| ANC 設定 | `FF 05 17 03 m s n` | `FE DC BA C0 FF 00 06 sn 17 03 m s n EF` |
| 状態取得 | `FF 03 FE 01 17` | `FE DC BA C0 FF 00 04 sn FE 01 17 EF` |

`m s n`: ノーマル `02 00 00` / ANC `01 <シーン> <レベル>` / 外音取り込み `03 01 <0〜6>`

## ソース構成
- `app/src/main/java/dev/local/qcyanc/protocol/` — フレームの組み立て・解析（Android 非依存）
- `ble/QcyGattClient.kt` — BLE 接続と GATT 操作
- `AncController.kt` — 切替ロジック（状態読み取り・連打・再試行・自動切断）
- `tile/AncTileService.kt` — クイック設定タイル（ノーマル / ANC / 外音取り込み / 順に切替）
- `MainActivity.kt` — 初回設定画面
- `verify/` — Android SDK なしで単体テストと型チェックを行う検証用ビルド（`cd verify && gradle test`）
