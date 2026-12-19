// SPDX-License-Identifier: GPL-3.0-only
import com.google.zxing.*;
import com.google.zxing.common.HybridBinarizer;
import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.File;

final class DecodeRoundTraceQr {
    public static void main(String[] args) throws Exception {
        BufferedImage image = ImageIO.read(new File(args[0]));
        int w = image.getWidth(), h = image.getHeight();
        int expected = Integer.parseInt(args[1]);
        if (w != expected || h != expected) throw new IllegalArgumentException(w + "x" + h + " != " + expected);
        double radius = Math.min(w, h) * 0.485;
        double centerX = w / 2.0, centerY = h / 2.0;
        int[] colors = new int[w * h];
        for (int y = 0, i = 0; y < h; y++) {
            for (int x = 0; x < w; x++, i++) {
                double dx = x + 0.5 - centerX, dy = y + 0.5 - centerY;
                colors[i] = dx * dx + dy * dy <= radius * radius ? image.getRGB(x, y) : 0xff000000;
            }
        }
        RGBLuminanceSource pixels = new RGBLuminanceSource(w, h, colors);
        System.out.println(new MultiFormatReader().decode(new BinaryBitmap(new HybridBinarizer(pixels))).getText());
    }
}
