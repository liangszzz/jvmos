/* A text console on the frame buffer the boot loader set up (multiboot2): on a PC without a serial port this is the only
 * output. Everything written to the serial console goes here too. The frame buffer is only ever written (mapped
 * write-combining); what is on screen is remembered in a text buffer, and only cells that change are redrawn. */
#include "kernel.h"
#include "fontdata.h"

#define MAX_COLS 240
#define MAX_ROWS 80

u64 fb_phys;
u32 fb_pitch, fb_width, fb_height, fb_bpp;

static u8 *fb;
static int cols, rows, scale, cx, cy, esc;
static char cells[MAX_ROWS][MAX_COLS], shown[MAX_ROWS][MAX_COLS];

static void draw(int r, int c)
{
	char ch = cells[r][c];
	const u8 *g = font8x16[ch >= 0x20 && ch < 0x7f ? ch - 0x20 : 0];
	shown[r][c] = ch;
	for (int y = 0; y < 16 * scale; y++) {
		u8 *p = fb + (u64)(r * 16 * scale + y) * fb_pitch + c * 8 * scale * (fb_bpp / 8);
		u8 bits = g[y / scale];
		for (int x = 0; x < 8 * scale; x++) { /* light grey on black: the same bytes whatever the colour order */
			u32 v = bits & (0x80 >> (x / scale)) ? 0x00c0c0c0 : 0;
			if (fb_bpp == 32) ((u32 *)p)[x] = v;
			else { p[3 * x] = v; p[3 * x + 1] = v; p[3 * x + 2] = v; }
		}
	}
}

static void redraw(void)
{
	for (int r = 0; r < rows; r++)
		for (int c = 0; c < cols; c++)
			if (cells[r][c] != shown[r][c]) draw(r, c);
}

static void newline(void)
{
	cx = 0;
	if (++cy < rows) return;
	cy = rows - 1;
	memcpy(cells[0], cells[1], (size_t)(rows - 1) * MAX_COLS);
	memset(cells[rows - 1], ' ', MAX_COLS);
	redraw();
}

void fbcon_write(const char *s, size_t n)
{
	if (!fb) return;
	for (size_t i = 0; i < n; i++) {
		u8 ch = s[i];
		if (esc) { /* drop ANSI escape sequences */
			if (esc == 1) esc = ch == '[' ? 2 : 0;
			else if (ch >= 0x40 && ch <= 0x7e) esc = 0;
			continue;
		}
		if (ch == 0x1b) { esc = 1; continue; }
		if (ch == '\n') { newline(); continue; }
		if (ch == '\r') { cx = 0; continue; }
		if (ch == '\t') ch = ' ';
		if (ch >= 0x80 && ch < 0xc0) continue; /* UTF-8 continuation: the lead byte shows as '?' */
		if (ch < 0x20) continue;
		if (cx >= cols) newline();
		cells[cy][cx] = ch < 0x7f ? ch : '?';
		draw(cy, cx++);
	}
}

void fbcon_init(void)
{
	if (!fb_phys || (fb_bpp != 32 && fb_bpp != 24) || !fb_width || !fb_height) return;
	scale = fb_width >= 2560 ? 2 : 1;
	cols = MIN((int)(fb_width / (8 * scale)), MAX_COLS);
	rows = MIN((int)(fb_height / (16 * scale)), MAX_ROWS);
	fb = (u8 *)mmio_map_wc(fb_phys, (u64)fb_pitch * fb_height);
	memset(cells, ' ', sizeof cells);
	for (u32 y = 0; y < fb_height; y++) memset(fb + (u64)y * fb_pitch, 0, fb_width * (fb_bpp / 8));
	memset(shown, ' ', sizeof shown);
	kprintf("jkern: screen %ux%u, %u bits, %dx%d text\n", fb_width, fb_height, fb_bpp, cols, rows);
}
