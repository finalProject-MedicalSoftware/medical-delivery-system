import assert from 'node:assert/strict';
import test from 'node:test';
import { mapPixelIndex } from '../app/maps/map-pixel-index.ts';

test('pixel centers and fractional cells use floor like backend rosToPixel', () => {
  assert.deepEqual(mapPixelIndex(10.5, 20.5, 100, 80), { px: 10, py: 20 });
  assert.deepEqual(mapPixelIndex(10.99, 20.01, 100, 80), { px: 10, py: 20 });
  assert.deepEqual(mapPixelIndex(11, 21, 100, 80), { px: 11, py: 21 });
});

test('image Y inversion indexes the same top-left cell as backend', () => {
  const height = 80;
  const gridY = 59.5; // ROS grid coordinate of image row 20 center.
  assert.deepEqual(mapPixelIndex(10.5, height - gridY, 100, height), { px: 10, py: 20 });
});

test('outside image and invalid dimensions have no cursor label', () => {
  for (const point of [[-0.01, 1], [100, 1], [1, -0.01], [1, 80], [NaN, 1]]) {
    assert.equal(mapPixelIndex(point[0], point[1], 100, 80), null);
  }
  assert.equal(mapPixelIndex(1, 1, 0, 80), null);
});
