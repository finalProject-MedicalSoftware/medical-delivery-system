/** @type {import('next').NextConfig} */
const nextConfig = {
  serverExternalPackages: ['ws'], // socket.send butuh optional deps (bufferutil) — ws tak boleh dibundel Next.
};

export default nextConfig;
