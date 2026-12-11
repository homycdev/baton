declare module 'qrcode-terminal' {
  interface GenerateOptions {
    /** Half-height blocks (two QR rows per terminal line). */
    small?: boolean;
  }
  interface QRCodeTerminal {
    generate(text: string, opts?: GenerateOptions, cb?: (qr: string) => void): void;
    setErrorLevel(level: 'L' | 'M' | 'Q' | 'H'): void;
  }
  const qrcode: QRCodeTerminal;
  export default qrcode;
}
