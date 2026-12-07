const semver = /^(0|[1-9]\d*)\.(0|[1-9]\d*)\.(0|[1-9]\d*)(?:-([0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*))?(?:\+[0-9A-Za-z-]+(?:\.[0-9A-Za-z-]+)*)?$/u;
const numeric = /^\d+$/u;

// Accept the CLI's surrounding banner and optional 'v', but validate the
// whole version token rather than treating a malformed suffix as a release.
export function parseVersion(banner) {
  const token = banner?.match(/\bv?(\d+\.\d+\.\d+[^\s(),]*)/u)?.[1];
  const match = token?.match(semver);
  if (!match) return;
  const [, major, minor, patch, suffix] = match;
  const prerelease = suffix?.split('.') ?? [];
  if (prerelease.some(part => numeric.test(part) && /^0\d/u.test(part))) return;
  return { release: [major, minor, patch], prerelease };
}

function compareIdentifier(left, right) {
  const leftNumeric = numeric.test(left);
  const rightNumeric = numeric.test(right);
  if (leftNumeric !== rightNumeric) return leftNumeric ? -1 : 1;
  // Compare lengths first for decimal integers without losing precision.
  if (leftNumeric && left.length !== right.length) return left.length - right.length;
  return left === right ? 0 : left < right ? -1 : 1;
}

export function atLeast(version, floor) {
  const minimum = parseVersion(floor);
  if (!version || !minimum) return false;
  for (let index = 0; index < 3; index++) {
    const order = compareIdentifier(version.release[index], minimum.release[index]);
    if (order) return order > 0;
  }
  const left = version.prerelease;
  const right = minimum.prerelease;
  if (!left.length || !right.length) return !left.length;
  for (let index = 0; index < Math.min(left.length, right.length); index++) {
    const order = compareIdentifier(left[index], right[index]);
    if (order) return order > 0;
  }
  return left.length >= right.length;
}
