(function (global) {
  'use strict';

  const NAV_ITEMS = [
    { href: '/dashboard', label: 'Dashboard', icon: '🌐', id: 'dashboard' },
    { href: '/prime', label: 'Prime Demo', icon: '🔢', id: 'prime' },
    { href: '/workloads', label: 'Workloads', icon: '📂', id: 'workloads' },
    { href: '/nodes', label: 'Nodes', icon: '💻', id: 'nodes' },
    { href: '/scanner', label: 'Scanner', icon: '📡', id: 'scanner' },
    { href: '/logs', label: 'Logs', icon: '📜', id: 'logs' }
  ];

  function escapeHtml(str) {
    if (str == null) return '';
    return String(str)
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;');
  }

  const activeErrorSources = new Map();
  function setErrorBanner(source, message) {
    if (message) {
      activeErrorSources.set(source, String(message));
    } else {
      activeErrorSources.delete(source);
    }
    const main = document.querySelector('main');
    if (!main) return;
    let banner = document.getElementById('ngFetchErrorBanner');
    if (activeErrorSources.size === 0) {
      if (banner) banner.style.display = 'none';
      return;
    }
    if (!banner) {
      banner = document.createElement('div');
      banner.id = 'ngFetchErrorBanner';
      banner.setAttribute('role', 'alert');
      banner.style.cssText = 'padding:10px 14px; border-radius:10px; background:rgba(239,68,68,0.12); border:1px solid rgba(239,68,68,0.4); color:#fca5a5; font-size:0.8rem; font-family:var(--font-mono);';
      main.insertBefore(banner, main.firstChild);
    }
    banner.style.display = 'block';
    banner.textContent = '⚠ ' + Array.from(activeErrorSources.entries()).map(([k, v]) => `${k}: ${v}`).join(' | ');
  }

  function isDeadNode(node) {
    if (!node) return true;
    const s = String(node.status || '').toUpperCase();
    return s === 'DEAD' || s === 'SUSPECTED_DEAD' || s === 'OFFLINE' || s === 'FAILED' || s === 'UNREACHABLE' || s === 'DEREGISTERED';
  }

  function formatBytes(bytes) {
    if (bytes == null || isNaN(bytes) || bytes <= 0) return 'n/a';
    const gb = bytes / (1024 ** 3);
    if (gb >= 1) return gb.toFixed(1) + ' GB';
    return (bytes / (1024 ** 2)).toFixed(0) + ' MB';
  }

  function formatDuration(ms) {
    if (ms == null || isNaN(ms) || ms < 0) return 'n/a';
    if (ms < 1000) return Math.round(ms) + ' ms';
    return (ms / 1000).toFixed(2) + ' s';
  }

  function formatDeviceIcon(node) {
    const text = ((node.osName || '') + ' ' + (node.hostname || '') + ' ' + (node.nodeId || '')).toLowerCase();
    if (text.includes('mac') || text.includes('darwin') || text.includes('apple')) return '🍏';
    if (text.includes('nux') || text.includes('ubuntu') || text.includes('debian')) return '🐧';
    return '🪟';
  }

  function calculateCapacityAllocation(nodes) {
    if (!nodes || nodes.length === 0) return [];
    let totalWeight = 0;
    const items = nodes.map(n => {
      const cores = n.cpuCores > 0 ? n.cpuCores : 1;
      const ramGb = n.totalMemoryBytes > 0 ? (n.totalMemoryBytes / (1024 ** 3)) : 4;
      const cpu = n.cpuUsage != null ? Number(n.cpuUsage) : null;
      const mem = n.memoryUsage != null ? Number(n.memoryUsage) : null;
      const risk = n.riskScore != null ? Number(n.riskScore) : (n.atRisk ? 0.75 : 0.0);

      const cpuHeadroom = cpu != null ? Math.max(0.1, Math.min(1.0, (100 - cpu) / 100)) : 0.5;
      const memHeadroom = mem != null ? Math.max(0.1, Math.min(1.0, (100 - mem) / 100)) : 0.5;
      const riskFactor = Math.max(0.2, Math.min(1.0, 1.0 - 0.6 * risk));
      const declared = cores * 1.0 + ramGb * 0.25;
      const weight = Math.max(0.01, declared * cpuHeadroom * memHeadroom * riskFactor);
      totalWeight += weight;

      return {
        node: n,
        cores,
        ramGb: ramGb.toFixed(1),
        cpuText: cpu != null ? cpu.toFixed(1) + '%' : 'n/a',
        riskText: risk.toFixed(2),
        weight
      };
    });

    return items.map(item => ({
      ...item,
      sharePct: totalWeight > 0 ? Math.round((item.weight / totalWeight) * 100) : Math.round(100 / items.length)
    }));
  }

  function showToast(title, detail, color = '#10b981') {
    let container = document.getElementById('ngToastContainer');
    if (!container) {
      container = document.createElement('div');
      container.id = 'ngToastContainer';
      document.body.appendChild(container);
    }
    const toast = document.createElement('div');
    toast.className = 'ng-toast';
    toast.style.borderColor = color;
    toast.innerHTML = `<span style="font-size:1.1rem;">🔔</span><div><b>${escapeHtml(title)}</b><br><span style="color:#cbd5e1;">${escapeHtml(detail)}</span></div>`;
    container.appendChild(toast);
    setTimeout(() => {
      toast.style.opacity = '0';
      setTimeout(() => toast.remove(), 350);
    }, 4200);
  }

  function copyElementText(elementId, btn) {
    const el = document.getElementById(elementId);
    if (!el) return;
    const text = el.value !== undefined ? el.value : el.innerText;
    if (!navigator.clipboard) {
      showToast('Copy unavailable', 'Select and copy the command manually.', '#f59e0b');
      return;
    }
    navigator.clipboard.writeText(text).then(() => {
      if (btn) {
        const orig = btn.textContent;
        btn.textContent = 'Copied!';
        setTimeout(() => { btn.textContent = orig; }, 1800);
      }
      showToast('Copied to clipboard', text.slice(0, 72));
    }).catch(() => {
      showToast('Copy failed', 'Select and copy the command manually.', '#ef4444');
    });
  }

  function renderHeader(activePage) {
    const header = document.getElementById('appHeader');
    if (!header) return;
    const linksHtml = NAV_ITEMS.map(item =>
      `<a href="${item.href}" class="nav-link${item.id === activePage ? ' active' : ''}">${item.icon} <span>${item.label}</span></a>`
    ).join('');

    header.innerHTML = `
      <a href="/dashboard" class="brand">
        <div class="brand-logo">⚡</div>
        <div>
          <div class="brand-title">
            <span>Next-Gen Control Plane</span>
            <span class="brand-ver">v2.4</span>
          </div>
          <div class="brand-subtitle">Distributed Predictive Fault-Tolerant Cluster</div>
        </div>
      </a>
      <nav class="page-nav" aria-label="Dashboard sections">${linksHtml}</nav>
      <div class="header-right">
        <div id="globalTopologyBadge" class="topology-badge standby">
          <span class="pulse-dot"></span>
          <span id="globalTopologyLabel">Connecting...</span>
        </div>
      </div>
    `;
  }

  let currentPendingNodeId = null;

  async function pollGlobalStatus() {
    try {
      const res = await fetch('/api/v1/topology');
      if (res.ok) {
        const data = await res.json();
        const badge = document.getElementById('globalTopologyBadge');
        const label = document.getElementById('globalTopologyLabel');
        if (badge && label) {
          const total = data.totalNodes || 0;
          const remote = data.remoteNodeCount || 0;
          if (total === 0) {
            badge.className = 'topology-badge standby';
            label.textContent = 'STANDBY (0 Nodes)';
          } else if (remote > 0) {
            badge.className = 'topology-badge';
            label.textContent = `CLUSTER (${total} Nodes, ${remote} Remote)`;
          } else {
            badge.className = 'topology-badge local';
            label.textContent = `LOCAL (${total} Worker${total === 1 ? '' : 's'})`;
          }
        }
      }
    } catch (_) {
      const label = document.getElementById('globalTopologyLabel');
      if (label) label.textContent = 'API Unreachable';
    }

    // Check pending Zero-Trust join requests across all pages
    const banner = document.getElementById('joinRequestAlertBanner');
    if (banner) {
      try {
        const r = await fetch('/api/v1/discovery/pending-requests');
        if (r.ok) {
          const reqs = await r.json();
          if (reqs && reqs.length > 0) {
            const top = reqs[0];
            currentPendingNodeId = top.nodeId;
            banner.style.display = 'flex';
            const sub = document.getElementById('bannerRequestSub');
            if (sub) {
              sub.textContent = `IP: ${top.ip || 'unknown'} • Host: ${top.hostname || top.nodeId} • ${top.cores || '?'} cores • ${top.ramGb ? Number(top.ramGb).toFixed(1) : '?'} GB RAM • Pending Approval`;
            }
          } else {
            banner.style.display = 'none';
            currentPendingNodeId = null;
          }
        }
      } catch (_) {}
    }
  }

  async function decidePending(action) {
    if (!currentPendingNodeId) return;
    const endpoint = action === 'approve' ? '/api/v1/discovery/approve-request' : '/api/v1/discovery/reject-request';
    try {
      const res = await fetch(endpoint, {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify({ nodeId: currentPendingNodeId })
      });
      if (res.ok) {
        showToast(
          action === 'approve' ? 'Node Approved' : 'Node Declined',
          currentPendingNodeId,
          action === 'approve' ? '#10b981' : '#ef4444'
        );
        pollGlobalStatus();
      }
    } catch (_) {}
  }

  function initPage(activePage) {
    renderHeader(activePage);
    const approveBtn = document.getElementById('bannerApproveBtn');
    const rejectBtn = document.getElementById('bannerRejectBtn');
    if (approveBtn) approveBtn.addEventListener('click', () => decidePending('approve'));
    if (rejectBtn) rejectBtn.addEventListener('click', () => decidePending('reject'));
    pollGlobalStatus();
    setInterval(pollGlobalStatus, 3000);
  }

  function buildJoinCommands(ip, port) {
    const host = ip || '127.0.0.1';
    const grpcPort = port || 50051;
    return {
      psLocal: `$env:ROLE="agent"; $env:CONTROL_PLANE_HOST="${host}"; $env:CONTROL_PLANE_PORT="${grpcPort}"; $env:TLS_ENABLED="false"; java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar`,
      bashLocal: `ROLE=agent CONTROL_PLANE_HOST=${host} CONTROL_PLANE_PORT=${grpcPort} TLS_ENABLED=false java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar`,
      psTls: `$env:ROLE="agent"; $env:CONTROL_PLANE_HOST="${host}"; $env:CONTROL_PLANE_PORT="${grpcPort}"; $env:TLS_ENABLED="true"; $env:NEXTGEN_ENROLLMENT_TOKEN="<token>"; java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar`,
      bashTls: `ROLE=agent CONTROL_PLANE_HOST=${host} CONTROL_PLANE_PORT=${grpcPort} TLS_ENABLED=true NEXTGEN_ENROLLMENT_TOKEN=<token> java -jar java-control-plane/target/control-plane-1.0-SNAPSHOT-all.jar`
    };
  }

  global.NGConsole = {
    initPage,
    escapeHtml,
    setErrorBanner,
    isDeadNode,
    formatBytes,
    formatDuration,
    formatDeviceIcon,
    calculateCapacityAllocation,
    showToast,
    copyElementText,
    buildJoinCommands,
    pollGlobalStatus
  };
})(window);
