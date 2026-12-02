import type { Metadata } from "next";
import localFont from "next/font/local";
import FontSizeInitializer from "@/components/FontSizeInitializer";
import "./globals.css";

const geistSans = localFont({
  src: "./fonts/GeistVF.woff",
  variable: "--font-geist-sans",
  weight: "100 900",
});
const geistMono = localFont({
  src: "./fonts/GeistMonoVF.woff",
  variable: "--font-geist-mono",
  weight: "100 900",
});

export const metadata: Metadata = {
  title: "AutoCut AI - Phân đoạn video bài giảng theo chủ đề",
  description: "Hệ thống tự động phân đoạn và cắt video bài giảng theo chủ đề nội dung (Spring Boot 3 + Next.js 14)",
};

export default function RootLayout({
  children,
}: Readonly<{
  children: React.ReactNode;
}>) {
  return (
    <html lang="en">
      <body
        className={`${geistSans.variable} ${geistMono.variable} antialiased`}
      >
        <FontSizeInitializer />
        {children}
      </body>
    </html>
  );
}
