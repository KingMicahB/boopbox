// Talks to the box over Bluetooth LE from this PC (Windows' own Bluetooth): connects to its
// "Nordic UART" service, sends lines, prints the lines that come back.
//   BoxBle.exe <steps file> [secret hex] [address hex]
// Steps file: one step per line. A number = seconds to listen; AUTH = sign in with the secret
// (after a {"c":"hi"}); anything else is sent as a line.
using System;
using System.Collections.Concurrent;
using System.IO;
using System.Linq;
using System.Security.Cryptography;
using System.Text;
using System.Text.RegularExpressions;
using System.Threading;
using Windows.Devices.Bluetooth;
using Windows.Devices.Bluetooth.Advertisement;
using Windows.Devices.Bluetooth.GenericAttributeProfile;
using Windows.Foundation;
using Windows.Storage.Streams;

public static class BoxBle {
    static readonly Guid Service = new Guid("6E400001-B5A3-F393-E0A9-E50E24DCCA9E");
    static readonly Guid Rx = new Guid("6E400002-B5A3-F393-E0A9-E50E24DCCA9E");
    static readonly Guid Tx = new Guid("6E400003-B5A3-F393-E0A9-E50E24DCCA9E");
    static readonly ConcurrentQueue<string> received = new ConcurrentQueue<string>();
    static readonly StringBuilder partial = new StringBuilder();
    static GattCharacteristic rx, tx;
    static string boxNonce = "";

    // Waits for a Windows Runtime call to finish (without the helper library, which needs the Windows SDK).
    static T Wait<T>(IAsyncOperation<T> op) {
        while (op.Status == AsyncStatus.Started) Thread.Sleep(10);
        if (op.Status != AsyncStatus.Completed) throw new Exception("failed: " + op.ErrorCode);
        return op.GetResults();
    }

    static IBuffer Buf(byte[] bytes) { var w = new DataWriter(); w.WriteBytes(bytes); return w.DetachBuffer(); }

    static byte[] Bytes(IBuffer buffer) { var r = DataReader.FromBuffer(buffer); var a = new byte[buffer.Length]; r.ReadBytes(a); return a; }

    static byte[] Hex(string s) { return Enumerable.Range(0, s.Length / 2).Select(i => Convert.ToByte(s.Substring(2 * i, 2), 16)).ToArray(); }

    static string Mac(string secretHex, string dataHex) {
        using (var h = new HMACSHA256(Hex(secretHex))) return BitConverter.ToString(h.ComputeHash(Hex(dataHex))).Replace("-", "").ToLower();
    }

    static void Show() {
        string line;
        while (received.TryDequeue(out line)) {
            Console.WriteLine("<<< " + line);
            var m = Regex.Match(line, "\"e\":\"hello\".*\"nonce\":\"([0-9a-f]{32})\"");
            if (m.Success) boxNonce = m.Groups[1].Value;
        }
    }

    static string Send(string line) {
        byte[] bytes = Encoding.UTF8.GetBytes(line + "\n");
        for (int at = 0; at < bytes.Length; at += 180) {
            byte[] piece = bytes.Skip(at).Take(180).ToArray();
            var status = Wait(rx.WriteValueAsync(Buf(piece), GattWriteOption.WriteWithResponse));
            if (status != GattCommunicationStatus.Success) return "write failed: " + status;
        }
        return "ok";
    }

    public static int Main(string[] args) {
        string[] steps = File.ReadAllLines(args[0]).Where(l => l.Trim().Length > 0).ToArray();
        string secret = args.Length > 1 ? args[1] : "";
        ulong address = args.Length > 2 ? Convert.ToUInt64(args[2], 16) : 0xB4BFE9DDC7DAUL;
        var started = DateTime.Now;
        // Windows only connects to something it has heard advertising: listen first.
        ulong heard = 0;
        short heardAt = 0;
        string wanted = args.Length > 3 ? args[3] : "BoopBox";
        var watcher = new BluetoothLEAdvertisementWatcher();
        watcher.ScanningMode = BluetoothLEScanningMode.Active;
        watcher.Received += (w, e) => {
            if (e.BluetoothAddress == address || (e.Advertisement.LocalName ?? "").StartsWith(wanted)) { heard = e.BluetoothAddress; heardAt = e.RawSignalStrengthInDBm; }
        };
        watcher.Start();
        for (int i = 0; i < 100 && heard == 0; i++) Thread.Sleep(100);
        watcher.Stop();
        if (heard == 0) { Console.WriteLine("scan: the box was not heard advertising"); return 1; }
        Console.WriteLine("scan: heard " + heard.ToString("X12") + " at " + heardAt + " dBm");
        address = heard;
        var device = Wait(BluetoothLEDevice.FromBluetoothAddressAsync(address));
        if (device == null) { Console.WriteLine("connect: device not found (is it advertising?)"); return 1; }
        var services = Wait(device.GetGattServicesForUuidAsync(Service, BluetoothCacheMode.Uncached));
        if (services.Status != GattCommunicationStatus.Success || services.Services.Count == 0) { Console.WriteLine("connect: service not found: " + services.Status); return 1; }
        var service = services.Services[0];
        var chars = Wait(service.GetCharacteristicsAsync(BluetoothCacheMode.Uncached));
        if (chars.Status != GattCommunicationStatus.Success) { Console.WriteLine("connect: characteristics: " + chars.Status); return 1; }
        rx = chars.Characteristics.FirstOrDefault(c => c.Uuid == Rx);
        tx = chars.Characteristics.FirstOrDefault(c => c.Uuid == Tx);
        if (rx == null || tx == null) { Console.WriteLine("connect: the two characteristics are not there"); return 1; }
        tx.ValueChanged += (sender, e) => {
            byte[] bytes = Bytes(e.CharacteristicValue);
            lock (partial) {
                foreach (char ch in Encoding.UTF8.GetString(bytes)) {
                    if (ch == '\n') { received.Enqueue(partial.ToString()); partial.Clear(); }
                    else partial.Append(ch);
                }
            }
        };
        var cccd = Wait(tx.WriteClientCharacteristicConfigurationDescriptorAsync(GattClientCharacteristicConfigurationDescriptorValue.Notify));
        if (cccd != GattCommunicationStatus.Success) { Console.WriteLine("connect: could not switch notifications on: " + cccd); return 1; }
        Console.WriteLine("connect: ok in " + (int)(DateTime.Now - started).TotalMilliseconds + " ms, name \"" + device.Name + "\"");

        foreach (string step in steps) {
            double seconds;
            if (double.TryParse(step, out seconds)) {
                var until = DateTime.Now.AddSeconds(seconds);
                while (DateTime.Now < until) { Show(); Thread.Sleep(50); }
            } else if (step == "AUTH") {
                const string mine = "101112131415161718191a1b1c1d1e1f";
                Console.WriteLine("    (the box must answer with mac " + Mac(secret, mine + boxNonce) + ")");
                string line = "{\"c\":\"auth\",\"nonce\":\"" + mine + "\",\"mac\":\"" + Mac(secret, boxNonce + mine) + "\"}";
                Console.WriteLine(">>> " + line);
                Console.WriteLine("    " + Send(line));
            } else {
                Console.WriteLine(">>> " + step);
                Console.WriteLine("    " + Send(step));
            }
        }
        Show();
        service.Dispose();
        device.Dispose();
        return 0;
    }
}
