// Impression ESC/POS par câble USB (adaptateur OTG) ou par le réseau (Wi-Fi, port 9100), code natif Android.
import { requireOptionalNativeModule } from "expo";
export default requireOptionalNativeModule("EscposPrinter");
