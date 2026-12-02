/** Pixel label for image coordinates. ROS world pose is calculated separately. */
export function mapPixelIndex(x: number, y: number, width: number, height: number): { px: number; py: number } | null {
  if (!Number.isFinite(x) || !Number.isFinite(y) || !Number.isInteger(width) || !Number.isInteger(height) ||
      width <= 0 || height <= 0 || x < 0 || y < 0 || x >= width || y >= height) return null;
  return { px: Math.floor(x), py: Math.floor(y) };
}
