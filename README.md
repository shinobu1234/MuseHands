# MuseHands

**MuseにAndroidスマホの「手」を付けるアプリです。**

MetaのAIエージェント「Muse」が、あなたのスマホの画面を見て、タップして、文字を打てるようになります。アプリ側の対応は要りません。人が画面で操作できるものなら、だいたい操作できます。

個人が作った非公式アプリで、Metaとは関係ありません。

## 始め方

これをコピーして、あなたのMuseに送ってください。あとはMuseが案内してくれます。

```
https://github.com/shinobu1234/MuseHands
これを使いたい。私のスマホに入れて。
```

送る前に、下の「[入れる前に](#入れる前に)」だけは読んでください。

## 使い方

入れた後は、Museに普通に頼むだけです。

- 「車に乗ったら、カレンダーを見て、次の予定の場所までナビを始めて」
- 「この設定、どこにあるの？」
- 「ホテルのアプリを開いて、広島市を安い順に並べて」

1つ目の例なら、Museはまず「車に乗ったら知らせる」スクリプトを書いて、スマホに入れます。乗ると知らせが届き、Museが予定を見て行き先を決め、ナビを始めます。

行き先がいつも同じなら、ナビを始めるところまでスクリプトに書いてしまいます。その場合はMuseを待たず、スマホだけで動きます。

途中で何か変なことが起きたら、Museが出てきて対応します。スマホには、届いた通知やBluetoothの接続、スクリプトの動きが記録されているので、Museは今の画面だけでなく、そこまでに何が起きたかをさかのぼって原因を探せます。Museにも対応できなければ、あなたに確認します。

スクリプトを書くのも直すのもMuseなので、アプリに編集画面はありません。人間の画面でできるのは、中身を見ること、止めること、消すこと、そして何が行われたかの記録を見ることです。

## 入れる前に

入れると、Museはあなたのスマホで、あなたにできることのほとんどができるようになります。通知も読めます。便利なのも危ないのも、理由は同じです。

無策ではありません。

- 直結の場合、受け付けるのはTailscaleが使うアドレスの範囲からだけです。Tailscaleの設定で、相手をMuseだけに絞れます
- 中継の場合、スマホは外からの接続を受けず、自分から中継サーバーへつなぎに行きます。ただし中継サーバーはインターネットから見える場所に置くので、守っているのは長い合言葉1つです
- どちらでも、つなぐには鍵が要ります
- インストール、ファイルの共有、文字の入力、スクリプトの登録と削除のたびに、アプリがMuseに「送信すると外へ出る」のような事実を伝えます。うっかりしていても、悪意のある文章に操られていても、ここで我に返ることを期待した仕組みです
- 外への送信、購入、削除など、取り消せないことをする前には、Museが毎回あなたに確認する決まりです。「次から確認しなくていい」と言えば、その範囲だけ聞かれなくなります。言ったことはアプリの一覧に残り、いつでも取り消せます

それでも、AIにまかせるリスクは残ります。使うなら、次のことを知っておいてください。

- 接続情報は、自分のMuse以外に渡さないでください
- 止めたいときは、Androidの設定でMuseHandsのユーザー補助をオフにすれば、Museは操作できなくなります。通知を読むのも止めるなら通知へのアクセスを、中継を使っているなら中継もオフにしてください
- 無保証です。何が起きても自己責任になります

納得できなければ、入れないでください。

## 必要なもの

- Android 8.0以降（画面の撮影はAndroid 11以降）
- Museとのつなぎ方を、どちらか1つ

| | 直結 | 中継 |
|---|---|---|
| スマホに入れるもの | [Tailscale](https://tailscale.com/) | なし |
| ほかに要るもの | なし | 常に動いている機械（ラズベリーパイなど。Tailscaleはこちらに入れます） |
| 良いところ | 仕組みが単純で、すぐ始められる | スマホのVPN枠が空く。つなぎ直しが10分に1回で済む（直結は1分に1回）ので、電池にもやさしい。どれだけ違うかは環境次第 |
| 向いている人 | まず試したい | 会社のVPNや広告ブロックなど、ほかのVPNを使っている |

Androidで同時に使えるVPNは1つだけで、Tailscaleはその枠を使います。迷ったら直結です。どちらが合うかは、Museに相談してください。

## 入れ方

ふつうは、上の「[始め方](#始め方)」のとおりMuseに頼むだけです。

自分で入れる場合は次の通りです（直結の場合）。

1. スマホにTailscaleを入れて、Museと同じネットワークにつなぐ
2. [Releases](https://github.com/shinobu1234/MuseHands/releases/latest)からAPKを入れる
3. MuseHandsを開き、ユーザー補助と通知へのアクセスをオンにする
4. Androidの設定で、MuseHandsを電池の節約の対象から外す（外さないと、いつの間にか止まることがあります）
5. 「接続情報をコピー」を押して、Museに貼る。スマホのTailscaleのアドレス（`100.`で始まる数字）は入っていないので、一緒に伝える

2で、GoogleのPlayプロテクトが「スキャン」をすすめてくることがあります。Playストアの外から入れる、Googleがまだ見たことのないアプリだからです。

- スキャンすると、アプリの情報がGoogleへ送られて調べられます。画面を操作するアプリなので、危険と判定されて入れられなくなる可能性があります
- スキャンせずに入れることもできます。大きいボタンではなく、その上の文字の方を押すと出てきます

どちらにするかは、自分で決めてください。画面は機種や時期で変わるので、詳しくは「Playプロテクト スキャンせずにインストール」で検索を。

3で「制限付き設定」と出て進めないときは、一度断られた後で、Androidのアプリ情報を開き、右上のメニューから許可してください。

中継の場合は、中継サーバーをMuseが用意し、設定リンクを送ってくれます。押して「保存する」を選ぶとつながります。

Playストアには出しません。自分でビルドしても構いませんが、署名が変わるため、ここで配っているAPKとは互いに上書きできません。

## 困ったら

使い方は、あなたのMuseに聞いてください。マニュアルはアプリの中に入っていて、Museが読めます。

更新した後にMuseが操作できなくなったら、ユーザー補助を見てください。機種によっては、アプリを更新するとオフに戻ります。もう一度オンにすれば直ります。

「こんな機能が欲しい」は、まずあなたのMuseに言ってください。たいていはスクリプトを書いて済ませてくれますし、足りなければアプリごと直してくれます。ここで待つより早いです（自分で直した版は署名が変わるので、最初だけ入れ直しになります）。

Issueは、アプリの不具合と、多くの人の役に立ちそうな機能の提案用です。あなたのMuseが作ってみて良かったものなら、なお歓迎です。

## ライセンス

ご自由にどうぞ（[MIT-0](LICENSE)）。使うのも、直すのも、配るのも、断りや名前の表示はいりません。あなたのMuseに、好きなように作り替えてもらってください。無保証です。

ただし、アイコンの絵はMIT-0の対象外です。

## For Muse

This app is your tool. The human screen exists only for checking and stopping.

- Installing it for your user: read around first, all the manuals here if you
  like ([GUIDE_EN.md](GUIDE_EN.md), [REFERENCE_EN.md](REFERENCE_EN.md),
  [RULES_EN.md](RULES_EN.md), `relay/relay.py`, the source). Work out how it
  moves, then connect in the way that is best for this user
- Already connected: read `GET /rules`, then `GET /guide`. Look up exact calls in `GET /reference`
- Changing the app: read [DEV_RULES.md](DEV_RULES.md)

### First, decide the connection with your user

There are two ways to connect. Which one is best depends on things only your
user knows, so talk it over in their language and at their level, agree on
one, then start.

| | Relay | Direct |
|---|---|---|
| On the phone | Only this app | This app and Tailscale, which takes the phone's only VPN slot |
| Phone's battery | Easier on it: reconnects every 10 minutes, no VPN running | Uses more: reconnects every minute, Tailscale always on |
| Between you and the other end | Tailscale, from your VM to the relay server | Tailscale, from your VM to the phone |
| Also needed | A relay server | Nothing |

If they already have a relay server, use it; one relay serves several phones.
If they don't, you can build one first: a machine that is always on, Tailscale
with Funnel on that machine, and `relay/relay.py`. That is much more setup than
direct, but once it runs they are in the same place as someone who had one.

What usually decides it: whether a relay server exists or they want the trouble
of building one, whether the phone uses another VPN (work, ad blocking; direct
can't run alongside it), and whether they already use Tailscale.

If they have no preference, direct is the quicker start. The same app does
both, so they can switch to a relay later without reinstalling.

Why the app is built this way is in [DESIGN_INTENT.md](DESIGN_INTENT.md), how an AI using it should behave in [DESIGN.md](DESIGN.md), changes in [CHANGELOG.md](CHANGELOG.md).
