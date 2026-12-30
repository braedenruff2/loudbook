package com.loudbook.app;
import java.util.Collections;
/** For run.sh: pairs with the two servers and prints the app's settings file with both PCs in it. Args: port code port code. */
public class Pair { public static void main(String[] a) throws Exception {
  PcLink m = PcLink.pair("127.0.0.1", Integer.parseInt(a[0]), a[1], "Emulator"), l = PcLink.pair("127.0.0.1", Integer.parseInt(a[2]), a[3], "Emulator");
  // (10.0.2.2: the runner, as the emulator sees it. The main PC in the settings as older versions wrote them)
  String back = PcPick.encode(Collections.singletonList(new PcPick.Pc(l.fp, l.token, "HOMELAB", "10.0.2.2", l.port, "10.0.2.2", "", false)));
  String[][] s = {{"pcHost", "10.0.2.2"}, {"pcFp", m.fp}, {"pcToken", m.token}, {"pcName", "MAINPC"}, {"pcBackups", back}, {"pcEngine", "natural"}};
  StringBuilder b = new StringBuilder("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n");
  for (String[] x : s) b.append("<string name=\"").append(x[0]).append("\">").append(x[1]).append("</string>\n");
  System.out.println(b.append("<int name=\"pcPort\" value=\"").append(m.port).append("\" />\n<boolean name=\"pcOn\" value=\"true\" />\n</map>"));
} }
