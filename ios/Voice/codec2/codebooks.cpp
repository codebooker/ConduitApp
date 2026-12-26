// Conduit 2026-12-25. Only the twenty M17 scalar codebooks are retained.
/*
 * This intermediary file and the files that used to create it are under
 * The LGPL. See the file COPYING.
 */

#include "defines.h"

/* codebook/lsp1.txt */
static float codes00[] =
{
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600
};
/* codebook/lsp2.txt */
static float codes01[] =
{
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700
};
/* codebook/lsp3.txt */
static float codes02[] =
{
	500,
	550,
	600,
	650,
	700,
	750,
	800,
	850,
	900,
	950,
	1000,
	1050,
	1100,
	1150,
	1200,
	1250
};
/* codebook/lsp4.txt */
static float codes03[] =
{
	700,
	800,
	900,
	1000,
	1100,
	1200,
	1300,
	1400,
	1500,
	1600,
	1700,
	1800,
	1900,
	2000,
	2100,
	2200
};
/* codebook/lsp5.txt */
static float codes04[] =
{
	950,
	1050,
	1150,
	1250,
	1350,
	1450,
	1550,
	1650,
	1750,
	1850,
	1950,
	2050,
	2150,
	2250,
	2350,
	2450
};
/* codebook/lsp6.txt */
static float codes05[] =
{
	1100,
	1200,
	1300,
	1400,
	1500,
	1600,
	1700,
	1800,
	1900,
	2000,
	2100,
	2200,
	2300,
	2400,
	2500,
	2600
};
/* codebook/lsp7.txt */
static float codes06[] =
{
	1500,
	1600,
	1700,
	1800,
	1900,
	2000,
	2100,
	2200,
	2300,
	2400,
	2500,
	2600,
	2700,
	2800,
	2900,
	3000
};
/* codebook/lsp8.txt */
static float codes07[] =
{
	2300,
	2400,
	2500,
	2600,
	2700,
	2800,
	2900,
	3000
};
/* codebook/lsp9.txt */
static float codes08[] =
{
	2500,
	2600,
	2700,
	2800,
	2900,
	3000,
	3100,
	3200
};
/* codebook/lsp10.txt */
static float codes09[] =
{
	2900,
	3100,
	3300,
	3500
};

const struct lsp_codebook lsp_cb[] =
{
	/* codebook/lsp1.txt */
	{
		1,
		4,
		16,
		codes00
	},
	/* codebook/lsp2.txt */
	{
		1,
		4,
		16,
		codes01
	},
	/* codebook/lsp3.txt */
	{
		1,
		4,
		16,
		codes02
	},
	/* codebook/lsp4.txt */
	{
		1,
		4,
		16,
		codes03
	},
	/* codebook/lsp5.txt */
	{
		1,
		4,
		16,
		codes04
	},
	/* codebook/lsp6.txt */
	{
		1,
		4,
		16,
		codes05
	},
	/* codebook/lsp7.txt */
	{
		1,
		4,
		16,
		codes06
	},
	/* codebook/lsp8.txt */
	{
		1,
		3,
		8,
		codes07
	},
	/* codebook/lsp9.txt */
	{
		1,
		3,
		8,
		codes08
	},
	/* codebook/lsp10.txt */
	{
		1,
		2,
		4,
		codes09
	},
	{ 0, 0, 0, 0 }
};

/* codebook/dlsp1.txt */
static float codes10[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};
/* codebook/dlsp2.txt */
static float codes11[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};
/* codebook/dlsp3.txt */
static float codes12[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};
/* codebook/dlsp4.txt */
static float codes13[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	250,
	300,
	350,
	400,
	450,
	500,
	550,
	600,
	650,
	700,
	750,
	800,
	850,
	900,
	950,
	1000,
	1050,
	1100,
	1150,
	1200,
	1250,
	1300,
	1350,
	1400
};
/* codebook/dlsp5.txt */
static float codes14[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	250,
	300,
	350,
	400,
	450,
	500,
	550,
	600,
	650,
	700,
	750,
	800,
	850,
	900,
	950,
	1000,
	1050,
	1100,
	1150,
	1200,
	1250,
	1300,
	1350,
	1400
};
/* codebook/dlsp6.txt */
static float codes15[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	250,
	300,
	350,
	400,
	450,
	500,
	550,
	600,
	650,
	700,
	750,
	800,
	850,
	900,
	950,
	1000,
	1050,
	1100,
	1150,
	1200,
	1250,
	1300,
	1350,
	1400
};
/* codebook/dlsp7.txt */
static float codes16[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};
/* codebook/dlsp8.txt */
static float codes17[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};
/* codebook/dlsp9.txt */
static float codes18[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};
/* codebook/dlsp10.txt */
static float codes19[] =
{
	25,
	50,
	75,
	100,
	125,
	150,
	175,
	200,
	225,
	250,
	275,
	300,
	325,
	350,
	375,
	400,
	425,
	450,
	475,
	500,
	525,
	550,
	575,
	600,
	625,
	650,
	675,
	700,
	725,
	750,
	775,
	800
};

const struct lsp_codebook lsp_cbd[] =
{
	/* codebook/dlsp1.txt */
	{
		1,
		5,
		32,
		codes10
	},
	/* codebook/dlsp2.txt */
	{
		1,
		5,
		32,
		codes11
	},
	/* codebook/dlsp3.txt */
	{
		1,
		5,
		32,
		codes12
	},
	/* codebook/dlsp4.txt */
	{
		1,
		5,
		32,
		codes13
	},
	/* codebook/dlsp5.txt */
	{
		1,
		5,
		32,
		codes14
	},
	/* codebook/dlsp6.txt */
	{
		1,
		5,
		32,
		codes15
	},
	/* codebook/dlsp7.txt */
	{
		1,
		5,
		32,
		codes16
	},
	/* codebook/dlsp8.txt */
	{
		1,
		5,
		32,
		codes17
	},
	/* codebook/dlsp9.txt */
	{
		1,
		5,
		32,
		codes18
	},
	/* codebook/dlsp10.txt */
	{
		1,
		5,
		32,
		codes19
	},
	{ 0, 0, 0, 0 }
};
