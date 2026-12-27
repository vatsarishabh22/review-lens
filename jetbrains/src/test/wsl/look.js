// What a project inside WSL answers, asked in a real IDE on Windows through JetBrains' Robot Server (wsl.yml): SHOP is its
// folder as Windows writes it, OUT the file that takes the answers, SCREEN whether to picture the whole screen (never a person's own). Its own thread: the server's call would run out.
function look() {
  var J = java.lang, P = java.nio.file.Path, F = java.nio.file.Files, pkg = 'io.github.vatsarishabh22.reviewlens.';
  var cl = com.intellij.ide.plugins.PluginManagerCore.getPlugin(com.intellij.openapi.extensions.PluginId.getId('io.github.vatsarishabh22.reviewlens')).getPluginClassLoader();
  function K(n) { return J.Class.forName(pkg + n, true, cl); }
  function why(e) { var t = e.javaException || e; while (t.getCause && t.getCause()) t = t.getCause(); return 'FAILED ' + t; }
  function out(s) { F.writeString(P.of(OUT), String(s) + '\n', java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); }
  function note(what, ask) { var t = J.System.currentTimeMillis(), a; try { a = String(ask()); } catch (e) { a = why(e); } out(what + ' (' + (J.System.currentTimeMillis() - t) + ' ms): ' + a.replace(/\r?\n/g, ' / ').substring(0, 500)); }
  function m(o, name, args) { var c = o instanceof J.Class ? o : o.getClass(), ms = c.getMethods(); for (var i = 0; i < ms.length; i++) if (ms[i].getName() == name && ms[i].getParameterCount() == args.length) { ms[i].setAccessible(true); return ms[i].invoke(o instanceof J.Class ? null : o, args); } throw 'no ' + name; }
  function make(n, args) { var cs = K(n).getConstructors(); for (var i = 0; i < cs.length; i++) if (cs[i].getParameterCount() == args.length) return cs[i].newInstance(args); throw 'no way to make ' + n; }
  function cli(dir, words) { var a = J.reflect.Array.newInstance(J.String, words.length); for (var i = 0; i < words.length; i++) a[i] = words[i]; return m(K('core.CliKt'), 'runCli', [dir, a, J.Boolean.TRUE, J.Integer.valueOf(60000)]); }
  var shop = P.of(SHOP), home = shop.getParent(), tree = home.resolve('tree'), mine = P.of(J.System.getProperty('user.home'));
  var client = function (d) { return make('core.GitClient', [d]); }, companion = K('core.GitClient').getField('Companion').get(null);
  var pm = com.intellij.openapi.project.ProjectManager.getInstance();
  for (var i = 0; i < 60 && pm.getOpenProjects().length == 0; i++) J.Thread.sleep(1000);
  if (pm.getOpenProjects().length == 0) { out('the command line opened no project: opened here'); com.intellij.ide.impl.ProjectUtil.openOrImport(shop, null, true); }
  var p = pm.getOpenProjects()[0]; J.Thread.sleep(10000);
  note('IDE', function () { return com.intellij.openapi.application.ApplicationInfo.getInstance().getFullApplicationName() + ' on ' + J.System.getProperty('os.name'); });
  note("the project's folder as the IDE says it", function () { return p.getBasePath(); });
  note('system a command runs on', function () { return cli(shop, ['uname', '-a']); });
  note('git', function () { return cli(shop, ['git', '--version']); });
  note('gh', function () { return cli(shop, ['gh', '--version']); });
  note("gh from the IDE's home folder", function () { return cli(mine, ['gh', '--version']); });
  note('home a command sees', function () { return cli(shop, ['printenv', 'HOME']); });
  note("the login shell's own variable, seen by a command", function () { return cli(shop, ['printenv', 'RL_FROM']); });
  note('the same through a login shell', function () { return cli(shop, ['bash', '-lc', 'echo $RL_FROM']); });
  note("the IDE's environment: HOME, RL_FROM, AppData", function () { var E = com.intellij.util.EnvironmentUtil; return [E.getValue('HOME'), E.getValue('RL_FROM'), E.getValue('AppData')].join(', '); });
  note('the ssh alias, from whose settings', function () { return String(cli(shop, ['ssh', '-G', 'work'])).split('\n').filter(function (l) { return /^hostname /.test(l); })[0]; });
  note("gh's accounts as Review Lens reads them", function () { return m(K('host.github.GitHubKind').getField('INSTANCE').get(null), 'held', ['github.com', m(client(shop), 'getMachine', [])]); });
  note("the checkout's folder", function () { return m(m(companion, 'forProject', [SHOP]), 'getRoot', []); });
  note("the same, from the IDE's spelling", function () { return m(m(companion, 'forProject', [p.getBasePath()]), 'getRoot', []); });
  note("git's own folder", function () { return m(client(shop), 'getGitDir', []); });
  note("git's own folder, in a worktree", function () { var d = m(client(tree), 'getGitDir', []); return d + ' there=' + F.exists(d); });
  var file; note("a file's path in the IDE", function () { file = com.intellij.openapi.vfs.LocalFileSystem.getInstance().refreshAndFindFileByNioFile(shop.resolve('a.py')); return file.getPath(); });
  note("that file within the checkout, by the IDE's spelling", function () { return m(m(companion, 'forProject', [p.getBasePath()]), 'within', [file.getPath()]); });
  note('ten git calls', function () { for (var i = 0; i < 10; i++) cli(shop, ['git', 'rev-parse', 'HEAD']); return 'done'; });
  function target() { return m(K('core.ReviewTarget').getField('Companion').get(null), 'forBranch', ['feat', 'main']); }
  function review(dir) { var g = client(dir), life = make('core.ReviewLifecycle', [g]), none = J.reflect.Proxy.newProxyInstance(cl, [J.Class.forName('kotlin.jvm.functions.Function1', true, cl)], new J.reflect.InvocationHandler({ invoke: function () { return null; } }));
    var began; try { began = m(life, 'start', [target(), m(g, 'revParse', ['feat']), none]); } catch (e) { return why(e); }
    var on = m(g, 'currentRef', []) + ' ' + F.readString(dir.resolve('a.py')).trim() + ' record at ' + m(life, 'getStateFile', []); return on + ' | ' + m(life, 'exit', []) + ' ' + m(g, 'currentRef', []); }
  note('a review started and exited', function () { return review(shop) + ' mine back=' + F.exists(shop.resolve('mine.txt')); });
  note('the same in a worktree', function () { return review(tree); });
  // never waits on the UI for good: a dialog in front of it would hold this script, and is what to know about
  function onUi(what) { var done = new java.util.concurrent.CountDownLatch(1), said = 'the UI gave no answer in 60 s'; java.awt.EventQueue.invokeLater(new J.Runnable({ run: function () { try { said = String(what()); } catch (e) { said = why(e); } done.countDown(); } })); done.await(60, java.util.concurrent.TimeUnit.SECONDS); return said; }
  function tab() { return com.intellij.openapi.wm.ToolWindowManager.getInstance(p).getToolWindow('Review'); }
  function windows() { var ws = java.awt.Window.getWindows(), t = []; for (var i = 0; i < ws.length; i++) if (ws[i].isShowing()) t.push(ws[i].getClass().getSimpleName() + ' "' + (ws[i].getTitle ? ws[i].getTitle() : '') + '"'); return t.join(', '); }
  note('windows open', function () { return onUi(windows); });
  note('the Review panel opens', function () { return onUi(function () { tab().show(null); return 'asked'; }); });
  J.Thread.sleep(20000);
  note('the Review panel', function () { return onUi(function () { var c = tab().getComponent(), said = [];
    (function all(k) { if (k.isShowing() && (k instanceof javax.swing.text.JTextComponent || k instanceof javax.swing.JLabel || k instanceof javax.swing.AbstractButton)) { var t = k.getText(); if (t) said.push(String(t)); } if (k instanceof java.awt.Container) { var cs = k.getComponents(); for (var i = 0; i < cs.length; i++) all(cs[i]); } })(c);
    return c.getWidth() + ' wide: ' + said.join(' / '); }); });
  note('windows open now', function () { return onUi(windows); });
  if (SCREEN) note('the screen', function () { var r = new java.awt.Rectangle(java.awt.Toolkit.getDefaultToolkit().getScreenSize()); javax.imageio.ImageIO.write(new java.awt.Robot().createScreenCapture(r), 'png', new java.io.File(OUT + '.png')); return r.width + ' x ' + r.height; });
  out('== done');
}
new java.lang.Thread(new java.lang.Runnable({ run: function () { try { look(); } catch (e) { java.nio.file.Files.writeString(java.nio.file.Path.of(OUT), 'STOPPED ' + e + '\n== done\n', java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); } } })).start();
