import { useRef } from "react";
import { Linking, Platform, PermissionsAndroid, Share, StyleSheet, View } from "react-native";
import { StatusBar } from "expo-status-bar";
import { WebView } from "react-native-webview";
import RNBluetoothClassic from "react-native-bluetooth-classic";
import html from "./src/caisseHtml";
import { ticketBytes, toBase64 } from "./src/escpos";
import EscposPrinter from "./modules/escpos-printer";

async function askBluetooth() {
  if (Platform.OS !== "android") return true;
  if (Platform.Version >= 31) {
    const r = await PermissionsAndroid.requestMultiple([
      PermissionsAndroid.PERMISSIONS.BLUETOOTH_CONNECT,
      PermissionsAndroid.PERMISSIONS.BLUETOOTH_SCAN,
    ]);
    if (r[PermissionsAndroid.PERMISSIONS.BLUETOOTH_CONNECT] !== PermissionsAndroid.RESULTS.GRANTED) return false;
  }
  if (!(await RNBluetoothClassic.isBluetoothEnabled())) {
    try { await RNBluetoothClassic.requestBluetoothEnabled(); } catch { return false; }
  }
  return true;
}

// Imprimantes branchées par câble USB (adaptateur OTG), par exemple l'Epson TM-T20III.
async function usbPrinters() {
  try { return EscposPrinter ? (await EscposPrinter.usbList()).map(d => ({ ...d, kind: "usb" })) : []; } catch { return []; }
}

async function print(address, ticket, paper) {
  let device = null;
  const connected = await RNBluetoothClassic.getConnectedDevices();
  device = connected.find(d => d.address === address) || null;
  if (!device) device = await RNBluetoothClassic.connectToDevice(address, { delimiter: "", charset: "ascii" });
  await RNBluetoothClassic.writeToDevice(address, toBase64(ticketBytes(ticket, paper)), "base64");
}

export default function App() {
  const web = useRef(null);
  const reply = msg => web.current?.injectJavaScript(`window.__fromNative && window.__fromNative(${JSON.stringify(msg)}); true;`);

  async function onMessage(e) {
    let msg;
    try { msg = JSON.parse(e.nativeEvent.data); } catch { return; }
    try {
      if (msg.type === "openUrl") {
        if (/^https:\/\/github\.com\//.test(msg.url || "")) await Linking.openURL(msg.url);
      } else if (msg.type === "share") {
        await Share.share({ message: msg.text, title: msg.filename });
      } else if (msg.type === "listPrinters") {
        const usb = await usbPrinters();
        let bt = [];
        if (await askBluetooth()) {
          try { bt = (await RNBluetoothClassic.getBondedDevices()).map(d => ({ name: d.name, address: d.address, kind: "bt" })); } catch {}
        } else if (!usb.length) return reply({ type: "error", message: "Autorisez le Bluetooth pour imprimer, ou branchez l'imprimante en USB." });
        reply({ type: "printers", devices: [...usb, ...bt] });
      } else if (msg.type === "print") {
        const b64 = () => toBase64(ticketBytes(msg.ticket, msg.paper));
        if (msg.kind === "usb") {
          if (!EscposPrinter) throw new Error("usb");
          await EscposPrinter.usbPrint(msg.address, b64());
        } else if (msg.kind === "net") {
          if (!EscposPrinter) throw new Error("net");
          await EscposPrinter.netPrint(msg.address, 9100, b64());
        } else {
          if (!(await askBluetooth())) return reply({ type: "error", message: "Autorisez le Bluetooth pour imprimer." });
          await print(msg.address, msg.ticket, msg.paper);
        }
        reply({ type: "printed" });
      }
    } catch (err) {
      reply({ type: "error", message: msg.kind === "usb"
        ? "Impression USB impossible. Vérifiez le câble et l'adaptateur, que l'imprimante est allumée, et acceptez l'autorisation USB."
        : "Impression impossible. Vérifiez que l'imprimante est allumée et proche du téléphone." });
    }
  }

  return (
    <View style={styles.root}>
      <StatusBar style="dark" />
      <WebView
        ref={web}
        source={{ html, baseUrl: "https://caisse-du-bar.app/" }}
        originWhitelist={["*"]}
        domStorageEnabled
        javaScriptEnabled
        onMessage={onMessage}
        setSupportMultipleWindows={false}
        style={styles.root}
      />
    </View>
  );
}

const styles = StyleSheet.create({ root: { flex: 1, backgroundColor: "#f6f3ee" } });
