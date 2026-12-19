// Loaded via NODE_OPTIONS=--require /opt/openvibe/android-shim.cjs.
// On Android SELinux blocks netlink uv_interface_addresses (os.networkInterfaces) with EACCES,
// which crashes @openchamber/web at startup. Fall back safely to a loopback-only interface list.
'use strict';

const os = require('os');

const NETLINK_PERM_CODES = new Set([
  'EACCES',
  'EPERM',
  'ENOTSUP',
  'EAFNOSUPPORT',
  'EOPNOTSUPP',
]);

function isNetlinkPermissionError(err) {
  if (!err || typeof err !== 'object') return false;
  if (typeof err.code === 'string') {
    if (NETLINK_PERM_CODES.has(err.code)) return true;
    if (err.code === 'ERR_SYSTEM_ERROR') {
      return Boolean(err.info && typeof err.info.code === 'string' && NETLINK_PERM_CODES.has(err.info.code));
    }
  }
  if (err.info && typeof err.info.code === 'string' && NETLINK_PERM_CODES.has(err.info.code)) return true;
  return false;
}

const originalNetworkInterfaces = os.networkInterfaces;
if (typeof originalNetworkInterfaces === 'function') {
  os.networkInterfaces = function networkInterfaces(...args) {
    try {
      return originalNetworkInterfaces.apply(this, args);
    } catch (err) {
      if (!isNetlinkPermissionError(err)) {
        throw err;
      }
      return {
        lo: [
          {
            address: '127.0.0.1',
            netmask: '255.0.0.0',
            family: 'IPv4',
            mac: '00:00:00:00:00:00',
            internal: true,
            cidr: '127.0.0.1/8',
          },
          {
            address: '::1',
            netmask: 'ffff:ffff:ffff:ffff:ffff:ffff:ffff:ffff',
            family: 'IPv6',
            mac: '00:00:00:00:00:00',
            internal: true,
            cidr: '::1/128',
            scopeid: 0,
          },
        ],
      };
    }
  };
}
