import socket
from dnslib import DNSRecord

# سيرفر الإحياء لألعاب PS2 الأصلية (PS Rewired / OpenSpy)
PS2_REVIVAL_DNS = "45.7.228.197"
# سيرفر DNS عام للإنترنت والألعاب المعدلة / الحديثة
GENERAL_DNS = "8.8.8.8"

# النطاقات التي تُوجَّه إلى سيرفر الإحياء
PS2_DOMAINS = [
    "scea.com",
    "playstation.com",
    "gamespy.com",
    "openspy.net",
    "socom",
    "killzone",
    "sony.com",
    "easports.com",
]

LISTEN_IP = "0.0.0.0"
LISTEN_PORT = 5353

def choose_upstream(domain_name):
    d = str(domain_name).lower()
    for target in PS2_DOMAINS:
        if target in d:
            return PS2_REVIVAL_DNS
    return GENERAL_DNS

def forward_query(data, upstream_ip):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    sock.settimeout(3)
    try:
        sock.sendto(data, (upstream_ip, 53))
        response, _ = sock.recvfrom(4096)
        return response
    except Exception as e:
        print(f"[-] خطأ في الاتصال بـ {upstream_ip}: {e}")
        return None
    finally:
        sock.close()

def main():
    server = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    server.bind((LISTEN_IP, LISTEN_PORT))
    print(f"[+] Smart DNS Proxy يعمل على {LISTEN_IP}:{LISTEN_PORT}")
    print(f"[+] PS2 الأصلية -> {PS2_REVIVAL_DNS}")
    print(f"[+] المعدلة والإنترنت -> {GENERAL_DNS}\n")

    while True:
        try:
            data, addr = server.recvfrom(4096)
            request = DNSRecord.parse(data)
            qname = request.q.qname
            upstream = choose_upstream(qname)

            mode = "PS2-OLD" if upstream == PS2_REVIVAL_DNS else "GENERAL"
            print(f"[{mode}] {qname} -> {upstream}")

            response = forward_query(data, upstream)
            if response:
                server.sendto(response, addr)
        except KeyboardInterrupt:
            print("\n[!] تم إيقاف البروكسي.")
            break
        except Exception as e:
            print(f"[-] خطأ: {e}")

if __name__ == "__main__":
    main()
