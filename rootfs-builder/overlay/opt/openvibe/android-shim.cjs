// Loaded via NODE_OPTIONS=--require /opt/openvibe/android-shim.cjs.
// On Android SELinux blocks netlink uv_interface_addresses (os.networkInterfaces) with EACCES,
// which crashes @openchamber/web at startup. Fall back safely to a loopback-only interface list.
'use strict';

const os = require('os');

const originalNetworkInterfaces = os.networkInterfaces;
if (typeof originalNetworkInterfaces === 'function') {
  os.networkInterfaces = function networkInterfaces(...args) {
    try {
      return originalNetworkInterfaces.apply(this, args);
    } catch (_err) {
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
        ],
      };
    }
  };
}
